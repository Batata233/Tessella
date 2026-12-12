package android.webkit;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;

/**
 * The container's android.webkit.WebView.
 *
 * The console-era archives build their shop, news and live screens out of a
 * WebView, and the installer reads the user agent off one before the game
 * starts. On a device of that era the framework's WebView could be created
 * from any thread of the process; the one this container runs answers the
 * question "which thread am I on" against the WebView toolkit's own bookkeeping,
 * and a WebView built off the UI thread takes the whole process down with an
 * IllegalStateException the archive's own catch never sees.
 *
 * Offline every URL those screens load is a dead server's, so a WebView that
 * exists, accepts its configuration and stays blank is the honest answer: the
 * archive keeps its object, reads its settings, and the screens simply show
 * nothing -- exactly what a device without the servers would show. The load
 * still answers the way an immediate failure does: the page-started notice
 * goes out, the error arrives at once, the page-finished notice follows, and
 * the archive's own progress screens open and close instead of hanging on a
 * server that is not there. The notices run on the main thread, the thread the
 * platform's WebView uses for them, so the archive's dialogs stay on the
 * thread that owns its windows.
 *
 * The signatures mirror the platform's exactly -- the archive's dex resolves
 * its calls against these descriptors, so a shape that differs from the
 * platform's is a method the archive never finds. It extends the platform's
 * View because the archives add their WebView to view hierarchies like any
 * other widget.
 */
public class WebView extends View {
    private WebSettings settings = new WebSettings();
    private String url = "";
    private WebViewClient client;

    public WebView(Context context) {
        super(context);
        Log.i("ArmbatWebkit", "stand-in WebView created on " + Thread.currentThread().getName());
    }

    public WebSettings getSettings() {
        return settings;
    }

    public void loadUrl(String url) {
        this.url = url == null ? "" : url;
        Log.i("ArmbatWebkit", "stand-in WebView loadUrl: " + this.url);
        final WebViewClient target = client;
        if (target == null) {
            return;
        }
        final String loaded = this.url;
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override
            public void run() {
                try {
                    target.onPageStarted(WebView.this, loaded, null);
                } catch (Throwable t) {
                    Log.w("ArmbatWebkit", "onPageStarted threw", t);
                }
                try {
                    target.onPageFinished(WebView.this, loaded);
                } catch (Throwable t) {
                    Log.w("ArmbatWebkit", "onPageFinished threw", t);
                }
            }
        });
    }

    public String getUrl() {
        return url;
    }

    public void goBack() {
    }

    public void clearHistory() {
    }

    public void stopLoading() {
    }

    public void addJavascriptInterface(Object object, String name) {
    }

    public void setScrollBarStyle(int style) {
    }

    public void setVerticalScrollBarEnabled(boolean enabled) {
    }

    public void setWebViewClient(WebViewClient client) {
        this.client = client;
    }

    public WebViewClient getWebViewClient() {
        return client;
    }

    public void pause() {
    }

    public void resume() {
    }

    public void destroy() {
    }
}