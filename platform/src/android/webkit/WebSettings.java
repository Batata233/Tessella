package android.webkit;

/**
 * The container's android.webkit.WebSettings.
 *
 * The half of the settings the console-era archives touch: the user agent the
 * installer stores on its device values and the switches the shop screens
 * flip before loading a page that no longer exists. Every setter drops what
 * it is given and the user agent answers a plausible handheld string, the one
 * a device of this shape would carry.
 *
 * The signatures mirror the platform's exactly -- the archive's dex resolves
 * its calls against these descriptors, so a shape that differs from the
 * platform's is a method the archive never finds.
 */
public class WebSettings {
    private static final String USER_AGENT =
            "Mozilla/5.0 (Linux; Android 13; SM-F946U) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Version/4.0 Chrome/120.0.0.0 Mobile Safari/537.36";

    private boolean javaScriptEnabled;
    private boolean loadsImagesAutomatically = true;
    private String defaultTextEncodingName = "UTF-8";
    private boolean supportMultipleWindows;
    private boolean loadWithOverviewMode;
    private boolean useWideViewPort;
    private boolean builtInZoomControls;

    public String getUserAgentString() {
        return USER_AGENT;
    }

    public void setJavaScriptEnabled(boolean flag) {
        javaScriptEnabled = flag;
    }

    public boolean getJavaScriptEnabled() {
        return javaScriptEnabled;
    }

    public void setSupportZoom(boolean flag) {
    }

    public void setLoadsImagesAutomatically(boolean flag) {
        loadsImagesAutomatically = flag;
    }

    public void setLightTouchEnabled(boolean flag) {
    }

    public void setAppCacheEnabled(boolean flag) {
    }

    public void setSavePassword(boolean flag) {
    }

    public void setDefaultTextEncodingName(String encoding) {
        if (encoding != null) {
            defaultTextEncodingName = encoding;
        }
    }

    // The switches an ad SDK's ad view turns on before loading its page. The
    // names follow the platform exactly -- including the getter of the first
    // pair, which the platform spells without the "get" prefix -- because the
    // archive's dex resolves its calls against these descriptors and a shape
    // that differs is a method the archive never finds.
    public void setSupportMultipleWindows(boolean flag) {
        supportMultipleWindows = flag;
    }

    public boolean supportMultipleWindows() {
        return supportMultipleWindows;
    }

    public void setLoadWithOverviewMode(boolean flag) {
        loadWithOverviewMode = flag;
    }

    public boolean getLoadWithOverviewMode() {
        return loadWithOverviewMode;
    }

    public void setUseWideViewPort(boolean flag) {
        useWideViewPort = flag;
    }

    public boolean getUseWideViewPort() {
        return useWideViewPort;
    }

    public void setBuiltInZoomControls(boolean flag) {
        builtInZoomControls = flag;
    }

    public void setDisplayZoomControls(boolean flag) {
    }

    public boolean getBuiltInZoomControls() {
        return builtInZoomControls;
    }

    public String getDefaultTextEncodingName() {
        return defaultTextEncodingName;
    }
}