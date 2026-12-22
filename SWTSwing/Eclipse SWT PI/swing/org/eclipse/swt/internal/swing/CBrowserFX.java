/*
 * Christopher Deckers (chrriis@nextencia.net)
 * http://www.nextencia.net
 *
 * See the file "readme.txt" for information on usage and redistribution of
 * this file, and for a DISCLAIMER OF ALL WARRANTIES.
 */
package org.eclipse.swt.internal.swing;

import java.awt.BorderLayout;
import java.awt.Container;
import java.awt.Cursor;
import java.awt.Image;
import java.util.List;
import java.util.concurrent.Callable;

import javax.swing.JPanel;
import javax.swing.SwingUtilities;

import org.eclipse.swt.SWT;
import org.eclipse.swt.SWTException;
import org.eclipse.swt.browser.Browser;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Display;

import javafx.application.Platform;
import javafx.concurrent.Worker;
import javafx.embed.swing.JFXPanel;
import javafx.scene.Scene;
import javafx.scene.web.PromptData;
import javafx.scene.web.WebEngine;
import javafx.scene.web.WebHistory;
import javafx.scene.web.WebView;
import netscape.javascript.JSObject;

/**
 * A browser with JavaScript, based on the JavaFX WebView. The web view and its engine
 * may only be used on the JavaFX thread.
 */
class CBrowserFXImplementation extends JPanel implements CBrowser {

	/**
	 * Scripts reach Java through prompt(), which the engine passes to a handler and which returns a string.
	 * A Java object in the page would be simpler, but would expose its methods to every web site.
	 */
	private static final String CALL_PROMPT = "org.eclipse.swt.browser.call";
	private static final String NAVIGATE_PROMPT = "org.eclipse.swt.browser.navigate";

	/** Copies a value and replaces undefined, which JavaFX would pass on as a string. */
	private static final String NORMALIZE_FUNCTION = "function n(v) {"
			+ "if(v === undefined || v === null) return null;"
			+ "if(Array.isArray(v)) return v.map(n);"
			+ "var t = typeof v;"
			+ "if(t == 'string' || t == 'number' || t == 'boolean') return v;";

	private static final String INVALID_VALUE = "org.eclipse.swt.browser.invalidValue";

	/** Lets location listeners decide about links, which JavaFX offers no hook for. */
	private static final String LINK_SCRIPT = "if(!window.$swtLinks) {window.$swtLinks = true;"
			+ "window.addEventListener('click', function(e) {"
			+ "if(e.defaultPrevented || e.button) return;"
			+ "var a = e.target;"
			+ "while(a && !(a.tagName && a.tagName.toLowerCase() == 'a' && a.href)) a = a.parentNode;"
			+ "if(!a || typeof a.href != 'string' || /^javascript:/i.test(a.href)) return;"
			+ "if(window.prompt('" + NAVIGATE_PROMPT + "', a.href) == 'false') e.preventDefault();"
			+ "}, false);}";

	private final Browser handle;
	private final Display display;
	private final JFXPanel panel;
	private final UserAttributeHandler userAttributeHandler;

	private WebView webView;
	private WebEngine webEngine;

	private volatile boolean isDisposed;
	private volatile FunctionHandler functionHandler;
	private volatile String pageScript = "";

	/** The last location that the listeners have accepted. */
	private volatile String acceptedLocation;

	CBrowserFXImplementation(Browser browser, int style) throws Exception {
		super(new BorderLayout());
		handle = browser;
		display = browser.getDisplay();
		// The first panel starts the JavaFX toolkit.
		panel = new JFXPanel();
		// Otherwise JavaFX ends for good when the first browser is closed.
		Platform.setImplicitExit(false);
		JavaFX.exitWith(display);
		userAttributeHandler = new UserAttributeHandler(panel);
		JavaFX.callOnFXThread(() -> {
			createWebView();
			return null;
		});
		add(panel, BorderLayout.CENTER);
		if((style & SWT.BORDER) != 0) {
			setBorder(LookAndFeelUtils.getStandardBorder());
		}
		Utils.installMouseListener(panel, handle);
		Utils.installKeyListener(panel, handle);
		Utils.installFocusListener(panel, handle);
		Utils.installComponentListener(this, handle);
	}

	private void createWebView() {
		webView = new WebView();
		webEngine = webView.getEngine();
		panel.setScene(new Scene(webView));
		webEngine.setPromptHandler(this::handlePrompt);
		webEngine.documentProperty().addListener((property, oldDocument, document) -> {
			if(document != null) {
				preparePage();
			}
		});
		webEngine.getLoadWorker().stateProperty().addListener((property, oldState, state) -> handleLoadState(state));
	}

	private String getLocationOnFXThread() {
		String location = webEngine.getLocation();
		return location == null || location.isEmpty()? "about:blank": location;
	}

	private void preparePage() {
		webEngine.executeScript(LINK_SCRIPT);
		String script = pageScript;
		if(!script.isEmpty()) {
			webEngine.executeScript(script);
		}
	}

	private void handleLoadState(Worker.State state) {
		if(isDisposed) {
			return;
		}
		switch(state) {
		case RUNNING: {
			// Navigation by a script. Links and calls of setUrl() have been accepted before.
			String location = getLocationOnFXThread();
			if(!"about:blank".equals(location) && !isSameLocation(location, acceptedLocation) && !isLocationAccepted(location)) {
				// WebKit crashes when the page is cancelled while it notifies about the start.
				Platform.runLater(() -> webEngine.getLoadWorker().cancel());
			}
			break;
		}
		case SUCCEEDED:
			preparePage();
			fireLocationChanged();
			break;
		case FAILED:
			// Clients that wait for the end of the loading must not wait forever.
			fireLocationChanged();
			break;
		default:
			break;
		}
	}

	private void fireLocationChanged() {
		BrowserLocationChangedEvent event = new BrowserLocationChangedEvent(this, getLocationOnFXThread());
		SwingUtilities.invokeLater(() -> {
			if(!isDisposed) {
				handle.processEvent(event);
			}
		});
	}

	private static boolean isSameLocation(String location1, String location2) {
		return location2 != null && normalizeLocation(location1).equals(normalizeLocation(location2));
	}

	private static String normalizeLocation(String location) {
		String normalized = location.replaceFirst("^file:/+", "file:/");
		return normalized.endsWith("/")? normalized.substring(0, normalized.length() - 1): normalized;
	}

	/** Asks the location listeners on the JavaFX thread. */
	private boolean isLocationAccepted(String location) {
		try {
			return JavaFX.callOnSWTThread(display, () -> fireLocationChanging(location));
		} catch(Exception e) {
			e.printStackTrace();
			return false;
		}
	}

	private boolean fireLocationChanging(String location) {
		if(isDisposed) {
			return false;
		}
		BrowserLocationChangingEvent event = new BrowserLocationChangingEvent(this, location);
		handle.processEvent(event);
		if(event.isConsumed()) {
			return false;
		}
		acceptedLocation = location;
		return !isDisposed;
	}

	private String handlePrompt(PromptData promptData) {
		if(NAVIGATE_PROMPT.equals(promptData.getMessage())) {
			return String.valueOf(isLocationAccepted(promptData.getDefaultValue()));
		}
		if(CALL_PROMPT.equals(promptData.getMessage())) {
			Object[] call = (Object[])toJava(webEngine.executeScript("window.$swtCall"));
			FunctionHandler handler = functionHandler;
			Object result = null;
			if(handler != null && !isDisposed && call != null && call.length == 3 && call[0] instanceof Double index
					&& call[1] instanceof String token && call[2] instanceof Object[] arguments) {
				try {
					result = JavaFX.callOnSWTThread(display, () -> isDisposed? null: handler.call(index.intValue(), token, arguments));
				} catch(Exception e) {
					e.printStackTrace();
				}
			}
			webEngine.executeScript("window.$swtResult = " + toScript(result));
		}
		return "";
	}

	/** Converts a value that has passed the normalize function. */
	private static Object toJava(Object value) {
		if(value instanceof Number number) {
			return number.doubleValue();
		}
		if(value instanceof JSObject jsArray) {
			Object[] array = new Object[((Number)jsArray.getMember("length")).intValue()];
			for(int i = 0; i < array.length; i++) {
				array[i] = toJava(jsArray.getSlot(i));
			}
			return array;
		}
		return value;
	}

	private static String toScript(Object value) {
		if(value instanceof Object[] array) {
			StringBuilder script = new StringBuilder("[");
			for(int i = 0; i < array.length; i++) {
				script.append(i == 0? "": ",").append(toScript(array[i]));
			}
			return script.append("]").toString();
		}
		if(value instanceof Number || value instanceof Boolean) {
			return value.toString();
		}
		if(value == null) {
			return "null";
		}
		String string = value.toString();
		StringBuilder script = new StringBuilder("\"");
		for(int i = 0; i < string.length(); i++) {
			char c = string.charAt(i);
			if(c == '"' || c == '\\' || c < 0x20 || c > 0x7E) {
				script.append(String.format("\\u%04x", (int)c));
			} else {
				script.append(c);
			}
		}
		return script.append("\"").toString();
	}

	public String getJavaCallDeclaration() {
		return "if(!window.callJava) {window.callJava = function callJava(index, token, args) {"
				+ NORMALIZE_FUNCTION + "return null;}"
				+ "var w = window.top;"
				+ "w.$swtCall = [index, token, n(args)];"
				+ "window.prompt('" + CALL_PROMPT + "', '');"
				+ "var r = w.$swtResult; w.$swtResult = null; return r;}};\n";
	}

	public void setFunctionHandler(FunctionHandler functionHandler) {
		this.functionHandler = functionHandler;
	}

	public void setPageScripts(List<String> scripts) {
		pageScript = String.join("\n", scripts);
	}

	public boolean isJavaScriptSupported() {
		return true;
	}

	public boolean execute(String script) {
		if(isDisposed) {
			return false;
		}
		try {
			JavaFX.callOnFXThread(() -> webEngine.executeScript(script));
			return true;
		} catch(Exception e) {
			return false;
		}
	}

	public Object evaluate(String script) {
		if(isDisposed) {
			return null;
		}
		String wrappedScript = "(function() {" + NORMALIZE_FUNCTION + "throw new Error('" + INVALID_VALUE + "');}"
				+ "return n((function() {\n" + script + "\n})());})()";
		try {
			return JavaFX.callOnFXThread(() -> toJava(webEngine.executeScript(wrappedScript)));
		} catch(Exception e) {
			String message = String.valueOf(e.getMessage());
			if(message.contains(INVALID_VALUE)) {
				throw new SWTException(SWT.ERROR_INVALID_RETURN_VALUE);
			}
			throw new SWTException(SWT.ERROR_FAILED_EVALUATE, message);
		}
	}

	private void runOnFXThread(Runnable runnable) {
		if(isDisposed) {
			return;
		}
		JavaFX.runOnFXThread(() -> {
			if(!isDisposed) {
				runnable.run();
			}
		});
	}

	private <T> T callOnFXThread(Callable<T> callable, T defaultValue) {
		if(isDisposed) {
			return defaultValue;
		}
		try {
			return JavaFX.callOnFXThread(callable);
		} catch(Exception e) {
			e.printStackTrace();
			return defaultValue;
		}
	}

	public boolean setURL(String url, String postData, String[] headers) {
		// Like the native browsers, accept a file path and a host name without scheme.
		String location = url.trim();
		if(location.startsWith("/")) {
			location = java.nio.file.Path.of(location).toUri().toString();
		} else if(location.startsWith("file://") && !location.startsWith("file:///")) {
			location = "file:///" + location.substring("file://".length());
		} else if(!location.matches("(?i)[a-z][a-z0-9+.-]*:.*") || location.matches("[^/:]+:\\d+(/.*)?")) {
			location = "http://" + location;
		}
		if(!fireLocationChanging(location)) {
			return false;
		}
		// TODO: postData and headers are not supported by the WebEngine.
		String finalLocation = location;
		runOnFXThread(() -> webEngine.load(finalLocation));
		return true;
	}

	public boolean setText(String html, boolean trusted) {
		if(!fireLocationChanging("about:blank")) {
			return false;
		}
		runOnFXThread(() -> webEngine.loadContent(html));
		return true;
	}

	public String getText() {
		return callOnFXThread(() -> {
			Object text = webEngine.executeScript("document.documentElement? document.documentElement.outerHTML: ''");
			return text instanceof String string? string: "";
		}, "");
	}

	public String getURL() {
		return callOnFXThread(this::getLocationOnFXThread, "about:blank");
	}

	public void stop() {
		runOnFXThread(() -> webEngine.getLoadWorker().cancel());
	}

	public void refresh() {
		runOnFXThread(() -> webEngine.reload());
	}

	private boolean canGo(int offset) {
		WebHistory history = webEngine.getHistory();
		int index = history.getCurrentIndex() + offset;
		return index >= 0 && index < history.getEntries().size();
	}

	private boolean go(int offset) {
		return callOnFXThread(() -> {
			if(!canGo(offset)) {
				return false;
			}
			webEngine.getHistory().go(offset);
			return true;
		}, false);
	}

	public boolean back() {
		return go(-1);
	}

	public boolean forward() {
		return go(1);
	}

	public boolean isBackEnabled() {
		return callOnFXThread(() -> canGo(-1), false);
	}

	public boolean isForwardEnabled() {
		return callOnFXThread(() -> canGo(1), false);
	}

	public void dispose() {
		if(isDisposed) {
			return;
		}
		isDisposed = true;
		JavaFX.runOnFXThread(() -> {
			// Ends scripts and media of the page.
			webEngine.load("about:blank");
		});
	}

	public void requestFocus() {
		panel.requestFocus();
	}

	public void setCursor(Cursor cursor) {
		panel.setCursor(cursor);
	}

	public Container getSwingComponent() {
		return panel;
	}

	public Control getSWTHandle() {
		return handle;
	}

	public UserAttributeHandler getUserAttributeHandler() {
		return userAttributeHandler;
	}

	public Container getClientArea() {
		return this;
	}

	public void setBackgroundImage(Image backgroundImage) {
		// The page covers the whole area.
	}

	public void setBackgroundInheritance(int backgroundInheritanceType) {
		// The page covers the whole area.
	}

	public javax.swing.JScrollBar getVerticalScrollBar() {
		return null;
	}

	public javax.swing.JScrollBar getHorizontalScrollBar() {
		return null;
	}

}
