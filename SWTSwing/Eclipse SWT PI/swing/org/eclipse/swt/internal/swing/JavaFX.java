/*
 * Christopher Deckers (chrriis@nextencia.net)
 * http://www.nextencia.net
 *
 * See the file "readme.txt" for information on usage and redistribution of
 * this file, and for a DISCLAIMER OF ALL WARRANTIES.
 */
package org.eclipse.swt.internal.swing;

import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;

import javax.swing.SwingUtilities;

import org.eclipse.swt.widgets.Display;

import javafx.application.Platform;

/**
 * Access to JavaFX, which is optional: SWTSwing does not ship it, but uses it when the user has added it
 * to the Java command line (--module-path and --add-modules). In OSGi, the system bundle exports these
 * modules and the fragment sees them through DynamicImport-Package.
 * <p>
 * Without JavaFX, only {@link #isAvailable()} may be called.
 * </p><p>
 * The JavaFX and the SWT thread call each other synchronously, for example when a script calls a
 * BrowserFunction that evaluates another script. A thread that waits for the other one therefore
 * executes the calls that arrive from there in the meantime.
 * </p>
 */
final class JavaFX {

	private JavaFX() {}

	private static final Object LOCK = new Object();
	private static final Queue<FutureTask<?>> fxTasks = new ArrayDeque<>();
	private static final Queue<FutureTask<?>> swtTasks = new ArrayDeque<>();

	private static Boolean isAvailable;

	/** Returns whether JavaFX with the web and swing modules is on the command line. It may still fail to start. */
	static synchronized boolean isAvailable() {
		if(isAvailable == null) {
			try {
				Class.forName("javafx.scene.web.WebView", false, JavaFX.class.getClassLoader());
				Class.forName("javafx.embed.swing.JFXPanel", false, JavaFX.class.getClassLoader());
				isAvailable = true;
				if(isGTKOnWayland()) {
					disable(new IllegalStateException("The Eclipse launcher has opened its splash screen on Wayland, but JavaFX needs X11."
							+ " Start Eclipse with the environment variable GDK_BACKEND=x11 or with -nosplash."));
				}
			} catch(ClassNotFoundException | LinkageError e) {
				isAvailable = false;
			}
		}
		return isAvailable;
	}

	/**
	 * Returns whether the Eclipse launcher has initialized GTK for Wayland in this process, to show the splash screen.
	 * JavaFX shares GTK with it, but only supports X11, and would crash the Java VM.
	 */
	private static boolean isGTKOnWayland() {
		String backend = System.getenv("GDK_BACKEND");
		return System.getProperty("org.eclipse.equinox.launcher.splash.location") != null
				&& System.getenv("WAYLAND_DISPLAY") != null
				&& (backend == null || !backend.startsWith("x11"));
	}

	/** Stops using JavaFX in this session, after it failed to start. */
	static synchronized void disable(Throwable reason) {
		isAvailable = false;
		System.err.println("SWTSwing: JavaFX was found but cannot be used, the browser runs without JavaScript: " + reason);
		reason.printStackTrace();
	}

	private static boolean isExitScheduled;

	/** Ends JavaFX with the display. Its thread is no daemon and would keep the application running. */
	static synchronized void exitWith(Display display) {
		if(!isExitScheduled) {
			isExitScheduled = true;
			display.disposeExec(Platform::exit);
		}
	}

	/** Executes the code on the JavaFX thread, after all code that was queued before, and does not wait. */
	static void runOnFXThread(Runnable runnable) {
		queueFXTask(new FutureTask<>(runnable, null));
	}

	private static void queueFXTask(FutureTask<?> task) {
		add(fxTasks, task);
		Platform.runLater(() -> drain(fxTasks));
	}

	/** Executes the code on the JavaFX thread and waits for the result. */
	static <T> T callOnFXThread(Callable<T> callable) throws Exception {
		if(Platform.isFxApplicationThread()) {
			return callable.call();
		}
		FutureTask<T> task = new FutureTask<>(callable);
		queueFXTask(task);
		return await(task, swtTasks);
	}

	/** Executes the code on the SWT thread and waits for the result. Called on the JavaFX thread. */
	static <T> T callOnSWTThread(Display display, Callable<T> callable) throws Exception {
		FutureTask<T> task = new FutureTask<>(callable);
		add(swtTasks, task);
		SwingUtilities.invokeLater(() -> {
			synchronized(LOCK) {
				if(swtTasks.isEmpty()) {
					return;
				}
			}
			UIThreadUtils.startExclusiveSection(display);
			try {
				drain(swtTasks);
			} finally {
				UIThreadUtils.stopExclusiveSection();
			}
		});
		return await(task, fxTasks);
	}

	private static void add(Queue<FutureTask<?>> tasks, FutureTask<?> task) {
		synchronized(LOCK) {
			tasks.add(task);
			LOCK.notifyAll();
		}
	}

	private static void drain(Queue<FutureTask<?>> tasks) {
		while(true) {
			FutureTask<?> task;
			synchronized(LOCK) {
				task = tasks.poll();
			}
			if(task == null) {
				return;
			}
			run(task);
		}
	}

	private static void run(FutureTask<?> task) {
		task.run();
		synchronized(LOCK) {
			LOCK.notifyAll();
		}
	}

	/** Waits for the task and executes the tasks that arrive for the current thread in the meantime. */
	private static <T> T await(FutureTask<T> task, Queue<FutureTask<?>> ownTasks) throws Exception {
		boolean isInterrupted = false;
		try {
			while(true) {
				FutureTask<?> ownTask;
				synchronized(LOCK) {
					while(!task.isDone() && ownTasks.isEmpty()) {
						try {
							LOCK.wait();
						} catch(InterruptedException e) {
							isInterrupted = true;
						}
					}
					if(task.isDone()) {
						break;
					}
					ownTask = ownTasks.poll();
				}
				run(ownTask);
			}
			return task.get();
		} catch(ExecutionException e) {
			if(e.getCause() instanceof Exception cause) {
				throw cause;
			}
			if(e.getCause() instanceof Error cause) {
				throw cause;
			}
			throw e;
		} finally {
			if(isInterrupted) {
				Thread.currentThread().interrupt();
			}
		}
	}

}
