package com.nacho.vrhome;

import android.app.Activity;
import android.content.Intent;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Message;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.content.IntentFilter;
import android.os.Handler;
import android.os.Looper;
import android.content.SharedPreferences;
import android.webkit.RenderProcessGoneDetail;
import android.widget.Toast;
import android.widget.FrameLayout;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.util.Base64;
import java.io.ByteArrayOutputStream;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.webkit.WebChromeClient;
import android.webkit.PermissionRequest;
import android.Manifest;
import android.content.pm.PackageManager;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.webkit.WebResourceResponse;
import android.webkit.CookieManager;
import java.io.ByteArrayInputStream;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * VR Home: muestra la pagina del visor dentro de un WebView y le pasa lo que el navegador no puede leer:
 * el giroscopio del control (3DoF) y los botones y joysticks.
 */
public class MainActivity extends Activity implements SensorEventListener {

    private WebView web;
    private boolean pageReady = false;

    private SensorManager padSensors = null;
    private Sensor padGyro = null;
    private String padName = "";
    private long lastNs = 0;
    private float accX = 0f, accY = 0f, accZ = 0f, accT = 0f;
    private long lastPushMs = 0;

    private PermissionRequest pendingCam;

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        super.onRequestPermissionsResult(code, perms, res);
        if (code == 77 && pendingCam != null) {
            if (res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED) pendingCam.grant(new String[]{PermissionRequest.RESOURCE_VIDEO_CAPTURE});
            else pendingCam.deny();
            pendingCam = null;
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        // Si la app se cae, guarda el error y lo muestra al abrirla de nuevo
        final SharedPreferences sp = getSharedPreferences("crash", MODE_PRIVATE);
        final Thread.UncaughtExceptionHandler old = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, ex) -> {
            try {
                StackTraceElement[] st = ex.getStackTrace();
                String where = st.length > 0 ? st[0].toString() : "";
                sp.edit().putString("last", ex.getClass().getSimpleName() + ": " + ex.getMessage() + " @ " + where).commit();
            } catch (Throwable ignored) { }
            if (old != null) old.uncaughtException(t, ex);
        });
        String last = sp.getString("last", null);
        if (last != null) {
            Toast.makeText(this, "Error anterior: " + last, Toast.LENGTH_LONG).show();
            sp.edit().remove("last").apply();
        }

        web = new WebView(this);
        root = new FrameLayout(this);
        root.addView(web, new FrameLayout.LayoutParams(-1, -1));
        setContentView(root);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setSupportMultipleWindows(true);
        s.setJavaScriptCanOpenWindowsAutomatically(true);
        s.setAllowFileAccess(true);

        web.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                pageReady = true;
                findPad();
            }

            @Override
            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
                // El motor web se cayó (suele ser falta de memoria): no cerrar la app, recargar
                Toast.makeText(MainActivity.this, detail.didCrash() ? "El visor se cayó, recargando..." : "Poca memoria, recargando el visor...", Toast.LENGTH_LONG).show();
                pageReady = false;
                try { ((android.view.ViewGroup) view.getParent()).removeView(view); view.destroy(); } catch (Throwable ignored) { }
                recreate();
                return true;
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, android.webkit.WebResourceRequest request) {
                try {
                    Uri u = request.getUrl();
                    if ("appassets.androidplatform.net".equals(u.getHost()) && u.getPath() != null && u.getPath().startsWith("/assets/")) {
                        String ap = u.getPath().substring(8);
                        String mt = "application/octet-stream", lo = ap.toLowerCase();
                        if (lo.endsWith(".html")) mt = "text/html"; else if (lo.endsWith(".js")) mt = "application/javascript"; else if (lo.endsWith(".wasm")) mt = "application/wasm"; else if (lo.endsWith(".json")) mt = "application/json"; else if (lo.endsWith(".css")) mt = "text/css"; else if (lo.endsWith(".png")) mt = "image/png";
                        Map<String, String> ah = new HashMap<>();
                        ah.put("Access-Control-Allow-Origin", "*");
                        return new WebResourceResponse(mt, mt.startsWith("text/") || mt.endsWith("javascript") ? "utf-8" : null, 200, "OK", ah, getAssets().open(ap));
                    }
                    if ("vrframe.local".equals(u.getHost())) {
                        byte[] b = lastFrame;
                        Map<String, String> h = new HashMap<>();
                        h.put("Access-Control-Allow-Origin", "*");
                        h.put("Cache-Control", "no-store");
                        return new WebResourceResponse("image/jpeg", null, 200, "OK", h, new ByteArrayInputStream(b == null ? new byte[0] : b));
                    }
                } catch (Throwable ignored) { }
                return super.shouldInterceptRequest(view, request);
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, android.webkit.WebResourceRequest request) {
                String u = request.getUrl().toString();
                if (u.startsWith("file:") || u.startsWith("https://appassets.androidplatform.net/")) return false;
                openExternal(u);
                return true;
            }
        });

        // Los enlaces externos (por ejemplo el buscador) se abren en el navegador del celular
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(final PermissionRequest request) {
                runOnUiThread(new Runnable() { @Override public void run() {
                    boolean cam = false;
                    for (String r : request.getResources()) if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(r)) cam = true;
                    if (!cam) { request.deny(); return; }
                    if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                        request.grant(new String[]{PermissionRequest.RESOURCE_VIDEO_CAPTURE});
                    } else {
                        if (pendingCam != null) pendingCam.deny();
                        pendingCam = request;
                        requestPermissions(new String[]{Manifest.permission.CAMERA}, 77);
                    }
                } });
            }
            @Override
            public boolean onCreateWindow(WebView view, boolean isDialog, boolean isUserGesture, Message resultMsg) {
                WebView tmp = new WebView(MainActivity.this);
                tmp.setWebViewClient(new WebViewClient() {
                    @Override
                    public boolean shouldOverrideUrlLoading(WebView v, android.webkit.WebResourceRequest request) {
                        openExternal(request.getUrl().toString());
                        return true;
                    }
                });
                WebView.WebViewTransport t = (WebView.WebViewTransport) resultMsg.obj;
                t.setWebView(tmp);
                resultMsg.sendToTarget();
                return true;
            }
        });

        initUsb();
        web.addJavascriptInterface(new Object() {
            @android.webkit.JavascriptInterface
            public void usbRetry() { runOnUiThread(() -> { usbAsked = false; try { findUsb(); } catch (Throwable ignored) { } }); }
            @android.webkit.JavascriptInterface
            public void openExternal(String url) { runOnUiThread(() -> { try { if (url != null && url.startsWith("https://")) { Intent it = new Intent(Intent.ACTION_VIEW, Uri.parse(url)); it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); startActivity(it); } } catch (Throwable t) { Toast.makeText(MainActivity.this, "No se pudo abrir: " + t, Toast.LENGTH_LONG).show(); } }); }
            @android.webkit.JavascriptInterface
            public void browserOpen(String url) { runOnUiThread(() -> { try { openBrowser(url); } catch (Throwable t) { Toast.makeText(MainActivity.this, "Navegador: " + t, Toast.LENGTH_LONG).show(); } }); }
            @android.webkit.JavascriptInterface
            public void frameMode(boolean url) { useUrl = url; }
            @android.webkit.JavascriptInterface
            public void browserClose() { runOnUiThread(() -> closeBrowser()); }
            @android.webkit.JavascriptInterface
            public void browserDark(boolean on) { runOnUiThread(() -> { darkOn = on; applyDark(); }); }
            @android.webkit.JavascriptInterface
            public void browserBack() { runOnUiThread(() -> { try { if (browser != null && browser.canGoBack()) browser.goBack(); } catch (Throwable ignored) { } }); }
            @android.webkit.JavascriptInterface
            public void browserScroll(double dy) { final int d = (int) dy; runOnUiThread(() -> { try { if (browser != null) browser.scrollBy(0, d); } catch (Throwable ignored) { } }); }
            @android.webkit.JavascriptInterface
            public void browserTap(double nx, double ny) { runOnUiThread(() -> tapBrowser((float) nx, (float) ny)); }
        }, "OculusNative");
        web.loadUrl("https://appassets.androidplatform.net/assets/index.html");
    }

    // ---- Navegador flotante: un WebView oculto detras del visor; se manda una foto cada ~300 ms al panel 3D
    private FrameLayout root;
    private WebView browser;
    private Bitmap shot;
    private Canvas shotCanvas;
    private boolean browserOn = false;
    private static final int BW = 1024, BH = 531;
    private volatile byte[] lastFrame = null;
    private volatile boolean useUrl = true;
    private volatile boolean encoding = false;
    private int frameNo = 0;
    private byte[] prevSent = null;
    private final ExecutorService enc = Executors.newSingleThreadExecutor();
    private final Runnable shotLoop = new Runnable() {
        @Override public void run() {
            if (!browserOn || browser == null) return;
            if (!encoding) {
                try {
                    if (shot == null) { shot = Bitmap.createBitmap(BW, BH, Bitmap.Config.ARGB_8888); shotCanvas = new Canvas(shot); }
                    shotCanvas.drawColor(0xffffffff);
                    browser.draw(shotCanvas);
                    final String title = browser.getTitle() == null ? "" : browser.getTitle();
                    final String url = browser.getUrl() == null ? "" : browser.getUrl();
                    // copiar el cuadro rapido y comprimir fuera del hilo principal para que la app no se trabe
                    final Bitmap copy = shot.copy(Bitmap.Config.ARGB_8888, false);
                    encoding = true;
                    enc.execute(() -> {
                        try {
                            ByteArrayOutputStream bo = new ByteArrayOutputStream(48 * 1024);
                            copy.compress(Bitmap.CompressFormat.JPEG, 60, bo);
                            copy.recycle();
                            final byte[] jpg = bo.toByteArray();
                            boolean same = prevSent != null && java.util.Arrays.equals(prevSent, jpg);
                            prevSent = jpg;
                            if (!same || frameNo == 0) {
                                lastFrame = jpg;
                                frameNo++;
                                final int n = frameNo;
                                if (useUrl) {
                                    uiHandler.post(() -> js("window.__browserFrame && __browserFrame(" + q("https://vrframe.local/f.jpg?" + n) + "," + q(url) + "," + q(title) + ")"));
                                } else {
                                    final String b64 = Base64.encodeToString(jpg, Base64.NO_WRAP);
                                    uiHandler.post(() -> js("window.__browserFrame && __browserFrame('data:image/jpeg;base64," + b64 + "'," + q(url) + "," + q(title) + ")"));
                                }
                            } else {
                                uiHandler.post(() -> js("window.__browserMeta && __browserMeta(" + q(url) + "," + q(title) + ")"));
                            }
                        } catch (Throwable ignored) { }
                        encoding = false;
                    });
                } catch (Throwable ignored) { encoding = false; }
            }
            uiHandler.postDelayed(this, 250);
        }
    };

    private void openBrowser(String url) {
        if (browser == null) {
            browser = new WebView(this);
            WebSettings bs = browser.getSettings();
            bs.setJavaScriptEnabled(true);
            bs.setDomStorageEnabled(true);
            bs.setLoadWithOverviewMode(true);
            bs.setUseWideViewPort(true);
            bs.setSupportMultipleWindows(false);
            bs.setSupportZoom(false);
            bs.setDatabaseEnabled(true);
            bs.setAllowFileAccess(false);
            bs.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
            bs.setCacheMode(WebSettings.LOAD_DEFAULT);
            try { CookieManager.getInstance().setAcceptCookie(true); CookieManager.getInstance().setAcceptThirdPartyCookies(browser, true); } catch (Throwable ignored) { }
            // sin esto, WebView.draw() sobre un bitmap suele salir en blanco
            browser.setLayerType(View.LAYER_TYPE_SOFTWARE, null);
            bs.setMediaPlaybackRequiresUserGesture(false);
            bs.setUserAgentString("Mozilla/5.0 (Linux; Android 14; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36");
            browser.setWebViewClient(new WebViewClient() {
                @Override public boolean shouldOverrideUrlLoading(WebView v, android.webkit.WebResourceRequest rq) {
                    String u = rq.getUrl().toString();
                    // intent://, market://, youtube:// y similares: no dejar que rompan la pagina
                    return !(u.startsWith("http:") || u.startsWith("https:") || u.startsWith("about:") || u.startsWith("data:") || u.startsWith("blob:"));
                }
                @Override public void onPageStarted(WebView v, String url, android.graphics.Bitmap fav) { applyDark(); }
                @Override public void onPageFinished(WebView v, String url) { applyDark(); }
                @Override public void onReceivedError(WebView v, android.webkit.WebResourceRequest rq, android.webkit.WebResourceError er) {
                    if (rq.isForMainFrame()) js("window.__browserStatus && __browserStatus(" + q("No cargó: " + er.getDescription()) + ")");
                }
                @Override public void onReceivedHttpError(WebView v, android.webkit.WebResourceRequest rq, android.webkit.WebResourceResponse rs) {
                    if (rq.isForMainFrame() && rs.getStatusCode() >= 400) js("window.__browserStatus && __browserStatus(" + q("Error " + rs.getStatusCode() + " del sitio") + ")");
                }
                @Override public void onReceivedSslError(WebView v, android.webkit.SslErrorHandler h, android.net.http.SslError e) {
                    h.cancel(); js("window.__browserStatus && __browserStatus('Error de seguridad (SSL) en el sitio')");
                }
            });
            browser.setWebChromeClient(new WebChromeClient() {
                @Override public void onProgressChanged(WebView v, int p) {
                    if (p < 100) js("window.__browserStatus && __browserStatus('Cargando " + p + "%')");
                }
            });
            // debajo del visor (index 0), tamano fijo; el visor lo tapa pero sigue dibujando
            root.addView(browser, 0, new FrameLayout.LayoutParams(BW, BH));
            browser.measure(View.MeasureSpec.makeMeasureSpec(BW, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(BH, View.MeasureSpec.EXACTLY));
            browser.layout(0, 0, BW, BH);
        }
        browserOn = true;
        try { browser.onResume(); browser.resumeTimers(); } catch (Throwable ignored) { }
        prevSent = null; frameNo = 0;
        browser.loadUrl(url);
        uiHandler.removeCallbacks(shotLoop);
        uiHandler.postDelayed(shotLoop, 400);
        uiHandler.postDelayed(() -> js("window.__reviveSensors && __reviveSensors()"), 700);
    }

    // Modo oscuro para cualquier sitio: invierte colores y deja las imagenes y videos como son
    private boolean darkOn = true;
    private static final String DARK_ON = "(function(){var id='__dk';if(document.getElementById(id))return;var s=document.createElement('style');s.id=id;s.textContent='html{filter:invert(1) hue-rotate(180deg)!important;background:#fff} img,picture,video,canvas,svg image,iframe[src*=youtube]{filter:invert(1) hue-rotate(180deg)!important}';(document.head||document.documentElement).appendChild(s)})();";
    private static final String DARK_OFF = "(function(){var e=document.getElementById('__dk');if(e)e.remove()})();";
    private void applyDark() {
        try { if (browser != null) browser.evaluateJavascript(darkOn ? DARK_ON : DARK_OFF, null); } catch (Throwable ignored) { }
    }

    private void closeBrowser() {
        browserOn = false;
        uiHandler.removeCallbacks(shotLoop);
        // No se llama a browser.onPause(): en algunos celulares frena los sensores (giro) de toda la app y la camara queda fija
        try { if (browser != null) { browser.stopLoading(); browser.loadUrl("about:blank"); } } catch (Throwable ignored) { }
        try { web.requestFocus(); } catch (Throwable ignored) { }
        js("window.__reviveSensors && __reviveSensors()");
    }

    private void tapBrowser(float nx, float ny) {
        try {
            if (browser == null) return;
            float x = Math.max(0f, Math.min(1f, nx)) * (BW - 1), y = Math.max(0f, Math.min(1f, ny)) * (BH - 1);
            long t = android.os.SystemClock.uptimeMillis();
            MotionEvent d = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0);
            MotionEvent u = MotionEvent.obtain(t, t + 60, MotionEvent.ACTION_UP, x, y, 0);
            browser.dispatchTouchEvent(d);
            uiHandler.postDelayed(() -> { try { browser.dispatchTouchEvent(u); } catch (Throwable ignored) { } }, 60);
        } catch (Throwable ignored) { }
    }

    private void openExternal(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Exception ignored) {
            // sin navegador
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        usbAsked = false;
        web.onResume();
        if (pageReady) findPad();
    }

    @Override
    protected void onPause() {
        super.onPause();
        stopPad();
        stopUsb();
        web.onPause();
    }


    // ---------- DualSense por cable USB (OTG): lectura directa del giroscopio, botones y sticks ----------

    private static final String ACTION_USB = "com.nacho.vrhome.USB_PERMISSION";
    private UsbManager usbMgr;
    private UsbDeviceConnection usbConn = null;
    private volatile boolean usbRun = false;
    private Thread usbThread = null;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private boolean usbAsked = false;

    private final BroadcastReceiver usbRx = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            if (!ACTION_USB.equals(i.getAction())) return;
            UsbDevice d = i.getParcelableExtra(UsbManager.EXTRA_DEVICE);
            boolean ok = i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
            if (ok && d != null) startUsb(d);
            else js("window.__nativeStatus && __nativeStatus(" + q("Permiso USB rechazado: tocá Permitir cuando Android pregunte") + ", false)");
        }
    };

    private void initUsb() {
        usbMgr = (UsbManager) getSystemService(Context.USB_SERVICE);
        IntentFilter f = new IntentFilter(ACTION_USB);
        if (android.os.Build.VERSION.SDK_INT >= 33) registerReceiver(usbRx, f, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(usbRx, f);
        uiHandler.postDelayed(usbPoll, 1500);
    }

    private final Runnable usbPoll = new Runnable() {
        @Override
        public void run() {
            try {
                if (usbConn == null && padGyro == null) {
                    findUsb();
                    js("window.__nativeStatus && __nativeStatus(" + q(padMsg + " | " + usbInfo()) + ", false)");
                }
            } catch (Throwable ignored) { }
            uiHandler.postDelayed(this, 2000);
        }
    };

    private void findUsb() {
        if (usbMgr == null) return;
        for (UsbDevice d : usbMgr.getDeviceList().values()) {
            if (d.getVendorId() != 0x054c) continue;
            if (d.getProductId() != 0x0ce6 && d.getProductId() != 0x0df2) continue; // DualSense y DualSense Edge
            if (usbMgr.hasPermission(d)) { startUsb(d); return; }
            if (!usbAsked) {
                usbAsked = true;
                Intent in = new Intent(ACTION_USB).setPackage(getPackageName());
                PendingIntent pi = PendingIntent.getBroadcast(this, 0, in, PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
                usbMgr.requestPermission(d, pi);
            }
            return;
        }
        usbAsked = false;
    }

    private String padMsg = "";

    private String usbInfo() {
        if (usbMgr == null) return "USB no disponible";
        StringBuilder sb = new StringBuilder("USB: ");
        int n = 0;
        for (UsbDevice d : usbMgr.getDeviceList().values()) {
            n++;
            sb.append(String.format("%04x:%04x", d.getVendorId(), d.getProductId())).append(usbMgr.hasPermission(d) ? "(permiso ok) " : "(sin permiso) ");
        }
        if (n == 0) sb.append("ningun dispositivo (revisa cable OTG)");
        return sb.toString();
    }

    private void stopUsb() {
        usbRun = false;
        if (usbConn != null) { try { usbConn.close(); } catch (Throwable ignored) { } }
        usbConn = null;
    }

    private void startUsb(UsbDevice d) {
        if (usbConn != null) return;
        UsbDeviceConnection c = usbMgr.openDevice(d);
        if (c == null) { js("window.__nativeStatus && __nativeStatus(" + q("No pude abrir el control por USB") + ", false)"); return; }
        UsbInterface hidIf = null; UsbEndpoint ep = null;
        for (int i = 0; i < d.getInterfaceCount() && ep == null; i++) {
            UsbInterface itf = d.getInterface(i);
            if (itf.getInterfaceClass() != UsbConstants.USB_CLASS_HID) continue;
            for (int k = 0; k < itf.getEndpointCount(); k++) {
                UsbEndpoint e = itf.getEndpoint(k);
                if (e.getDirection() == UsbConstants.USB_DIR_IN && e.getType() == UsbConstants.USB_ENDPOINT_XFER_INT) { hidIf = itf; ep = e; break; }
            }
        }
        if (ep == null || !c.claimInterface(hidIf, true)) {
            c.close();
            js("window.__nativeStatus && __nativeStatus(" + q("No pude leer el control por USB (interfaz no disponible)") + ", false)");
            return;
        }
        usbConn = c; usbRun = true;
        final UsbEndpoint fep = ep; final UsbDeviceConnection fc = c;
        js("window.__nativeStatus && __nativeStatus(" + q("DualSense por USB") + ", true)");
        usbThread = new Thread(() -> usbLoop(fc, fep), "dualsense-usb");
        usbThread.start();
    }

    private static final int[] BTN_KEYS = {96, 97, 99, 100, 102, 103, 104, 105, 109, 108, 106, 107}; // A,B,X,Y,L1,R1,L2,R2,Select,Start,L3,R3
    private int prevMask = 0;

    private void usbLoop(UsbDeviceConnection c, UsbEndpoint ep) {
        byte[] b = new byte[Math.max(64, ep.getMaxPacketSize())];
        long last = 0, lastPush = 0;
        float ax = 0, ay = 0, az = 0, at = 0;
        final float K = (float) (Math.PI / 180.0 / 16.4);
        while (usbRun) {
            int n = c.bulkTransfer(ep, b, b.length, 200);
            if (n < 0) { if (!usbRun) break; continue; }
            if (n < 22 || (b[0] & 0xff) != 0x01) continue;
            long now = System.nanoTime();
            float gx = (short) ((b[16] & 0xff) | (b[17] << 8)) * K;
            float gy = (short) ((b[18] & 0xff) | (b[19] << 8)) * K;
            float gz = (short) ((b[20] & 0xff) | (b[21] << 8)) * K;
            if (last != 0) {
                float dt = (now - last) / 1.0e9f;
                if (dt > 0f && dt < 0.1f) { ax += gx * dt; ay += gz * dt; az += gy * dt; at += dt; } // ejes ordenados como los de Android: yaw en la 3.ª posicion
            }
            last = now;
            // botones: byte 8 (cruceta y figuras), 9 (gatillos y menu), 10 (PS, touchpad)
            int b8 = b[8] & 0xff, b9 = b[9] & 0xff;
            int mask = 0;
            if ((b8 & 0x20) != 0) mask |= 1;        // cruz -> A
            if ((b8 & 0x40) != 0) mask |= 1 << 1;   // circulo -> B
            if ((b8 & 0x10) != 0) mask |= 1 << 2;   // cuadrado -> X
            if ((b8 & 0x80) != 0) mask |= 1 << 3;   // triangulo -> Y
            if ((b9 & 0x01) != 0) mask |= 1 << 4;   // L1
            if ((b9 & 0x02) != 0) mask |= 1 << 5;   // R1
            if ((b9 & 0x04) != 0) mask |= 1 << 6;   // L2
            if ((b9 & 0x08) != 0) mask |= 1 << 7;   // R2
            if ((b9 & 0x10) != 0) mask |= 1 << 8;   // crear
            if ((b9 & 0x20) != 0) mask |= 1 << 9;   // opciones
            if ((b9 & 0x40) != 0) mask |= 1 << 10;  // L3
            if ((b9 & 0x80) != 0) mask |= 1 << 11;  // R3
            int diff = mask ^ prevMask;
            if (diff != 0) {
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < BTN_KEYS.length; i++) if ((diff & (1 << i)) != 0) sb.append("window.__nativeKey&&__nativeKey(").append(BTN_KEYS[i]).append(',').append((mask & (1 << i)) != 0).append(");");
                prevMask = mask;
                postJs(sb.toString());
            }
            if (now / 1000000L - lastPush >= 12) {
                lastPush = now / 1000000L;
                int hat = b8 & 0x0f; float hx = 0, hy = 0;
                if (hat == 0 || hat == 1 || hat == 7) hy = -1; else if (hat >= 3 && hat <= 5) hy = 1;
                if (hat >= 1 && hat <= 3) hx = 1; else if (hat >= 5 && hat <= 7) hx = -1;
                String pad = "window.__nativePad&&__nativePad(" + ((b[1] & 0xff) - 128) / 128f + "," + ((b[2] & 0xff) - 128) / 128f + ","
                        + ((b[3] & 0xff) - 128) / 128f + "," + ((b[4] & 0xff) - 128) / 128f + "," + (b[5] & 0xff) / 255f + "," + (b[6] & 0xff) / 255f + "," + hx + "," + hy + ");";
                String gyro = at > 0f ? "window.__nativeGyro&&__nativeGyro(" + ax + "," + ay + "," + az + "," + at + ");" : "";
                postJs(pad + gyro);
                ax = 0; ay = 0; az = 0; at = 0;
            }
        }
    }

    private void postJs(final String code) {
        runOnUiThread(() -> js(code));
    }

    // ---------- giroscopio del control ----------

    private void stopPad() {
        if (padSensors != null) {
            padSensors.unregisterListener(this);
        }
        padSensors = null;
        padGyro = null;
        lastNs = 0;
    }

    private void js(String code) {
        try {
            if (web != null && pageReady) web.evaluateJavascript(code, null);
        } catch (Throwable ignored) { }
    }

    private static String q(String s) {
        return "'" + s.replace("\\", "\\\\").replace("'", "\\'") + "'";
    }

    /** Busca un control con giroscopio y empieza a leerlo. */
    private void findPad() {
        try { findPadInner(); } catch (Throwable t) { js("window.__nativeStatus && __nativeStatus(" + q("Error buscando el control: " + t) + ", false)"); }
    }

    private void findPadInner() {
        stopPad();
        String found = "";
        boolean padSeen = false;
        int[] ids = InputDevice.getDeviceIds();
        for (int id : ids) {
            InputDevice d = InputDevice.getDevice(id);
            if (d == null) continue;
            int src = d.getSources();
            boolean isPad = (src & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
                    || (src & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK;
            if (!isPad) continue;
            padSeen = true;
            found = d.getName();
            SensorManager sm = d.getSensorManager();
            Sensor g = (sm == null) ? null : sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
            if (g != null) {
                padSensors = sm;
                padGyro = g;
                padName = d.getName();
                break;
            }
        }
        if (padGyro != null) {
            padSensors.registerListener(this, padGyro, SensorManager.SENSOR_DELAY_GAME);
            js("window.__nativeStatus && __nativeStatus(" + q(padName) + ", true)");
        } else if (padSeen) {
            js("window.__nativeStatus && __nativeStatus(" + q(padMsg = "Android no muestra el giroscopio de '" + found + "' por Bluetooth") + ", false)");
        } else {
            js("window.__nativeStatus && __nativeStatus(" + q(padMsg = "No hay control conectado todavia") + ", false)");
        }
        if (padSeen) {
            js("window.__nativePad && __nativePad(0,0,0,0,0,0,0,0)");
        }
    }

    @Override
    public void onSensorChanged(SensorEvent e) {
        if (e.sensor != padGyro) return;
        if (lastNs != 0) {
            float dt = (e.timestamp - lastNs) / 1.0e9f;
            if (dt > 0f && dt < 0.1f) {
                accX += e.values[0] * dt;
                accY += e.values[1] * dt;
                accZ += e.values[2] * dt;
                accT += dt;
            }
        }
        lastNs = e.timestamp;
        long now = System.currentTimeMillis();
        if (now - lastPushMs >= 12 && accT > 0f) {
            lastPushMs = now;
            js("window.__nativeGyro && __nativeGyro(" + accX + "," + accY + "," + accZ + "," + accT + ")");
            accX = 0f; accY = 0f; accZ = 0f; accT = 0f;
        }
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
    }

    // ---------- botones y joysticks ----------

    private static float axis(MotionEvent e, int a) {
        return e.getAxisValue(a);
    }

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent e) {
        boolean joy = (e.getSource() & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK;
        if (joy && e.getAction() == MotionEvent.ACTION_MOVE) {
            float lt = Math.max(axis(e, MotionEvent.AXIS_LTRIGGER), axis(e, MotionEvent.AXIS_BRAKE));
            float rt = Math.max(axis(e, MotionEvent.AXIS_RTRIGGER), axis(e, MotionEvent.AXIS_GAS));
            js("window.__nativePad && __nativePad("
                    + axis(e, MotionEvent.AXIS_X) + "," + axis(e, MotionEvent.AXIS_Y) + ","
                    + axis(e, MotionEvent.AXIS_Z) + "," + axis(e, MotionEvent.AXIS_RZ) + ","
                    + lt + "," + rt + ","
                    + axis(e, MotionEvent.AXIS_HAT_X) + "," + axis(e, MotionEvent.AXIS_HAT_Y) + ")");
            return true;
        }
        return super.dispatchGenericMotionEvent(e);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        boolean fromPad = (e.getSource() & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
                || (e.getSource() & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK;
        int code = e.getKeyCode();
        if (code == KeyEvent.KEYCODE_BACK) {
            // El boton "atras" (o el B/Select de algunos controles) vuelve atras en el menu, no cierra la app
            if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() > 0) return true;
            js("window.__nativeKey && __nativeKey(97," + (e.getAction() == KeyEvent.ACTION_DOWN ? "true" : "false") + ")");
            return true;
        }
        if (fromPad && (KeyEvent.isGamepadButton(code)
                || (code >= KeyEvent.KEYCODE_DPAD_UP && code <= KeyEvent.KEYCODE_DPAD_RIGHT))) {
            if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() > 0) return true;
            boolean down = e.getAction() == KeyEvent.ACTION_DOWN;
            js("window.__nativeKey && __nativeKey(" + code + "," + (down ? "true" : "false") + ")");
            return true;
        }
        return super.dispatchKeyEvent(e);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        stopUsb();
        browserOn = false;
        enc.shutdownNow();
        uiHandler.removeCallbacksAndMessages(null);
        try { if (browser != null) browser.destroy(); } catch (Throwable ignored) { }
        try { unregisterReceiver(usbRx); } catch (Throwable ignored) { }
    }

    @Override
    public void onBackPressed() {
        js("window.__vr && __vr.ui.back()");
    }
}
