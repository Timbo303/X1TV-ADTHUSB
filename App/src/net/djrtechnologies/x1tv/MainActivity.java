// SPDX-License-Identifier: GPL-2.0-only
package net.djrtechnologies.x1tv;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Live TV: full-screen picture, instant channel surfing, offline channel database. */
public final class MainActivity extends Activity implements SurfaceHolder.Callback, Player.Listener, GuideView.Host, RecordingsView.Host, WeakBroadcastView.Host,
        BroadcasterApp.Host, Dvr.Host, DvrView.Host {
    private static final String TAG = "X1TV";
    private static final String ACTION_PERMISSION = "net.djrtechnologies.x1tv.USB_PERMISSION";
    private static final String STOCK_TV = "com.zva3.mobile.litetvandroid";
    private static final String WATCH = STOCK_TV + ".action.watch";
    private static final int VENDOR = 0x048d, PRODUCT = 0xa40a;
    private static final long BANNER_MS = 4500, BAR_MS = 15000, ENTRY_MS = 1800;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Object engineLock = new Object();
    private HandlerThread statusThread, guideThread;
    private Handler statusHandler, guideHandler;
    private Guide guide;
    private GuideView guideView;
    private InternetView internetView;
    private volatile LiveDash broadband;
    private volatile int dashService;
    private final java.util.Map<String,Engine.Delivered> manifests = new java.util.HashMap<>();
    private final java.util.Map<String,Long> manifestTimes = new java.util.HashMap<>();
    private volatile int tunedRf;
    private SharedPreferences prefs;
    private UsbManager usb;

    // Tuner, guarded by engineLock for cross-thread use. The UI thread owns the fields.
    private Engine engine;
    private UsbDeviceConnection connection;
    private boolean opening, permissionAsked;
    private volatile boolean started;
    private boolean stockAvailable, tunerBusy, returningFromSettings;
    private volatile Channel pendingWatch;
    private Player player;
    private SurfaceHolder surface;

    // Channels and zap state (UI thread).
    private List<Channel> channels = new ArrayList<>();
    private List<WeakBroadcast> weak = new ArrayList<>();   // ATSC 3.0 seen by the last scan, too weak to list
    // Weak broadcast page: the RF tuned for its signaling alone, read live like Signal Info.
    private WeakBroadcast weakShown;
    private int weakIndex, weakGen;
    private Engine.Status weakStatus;
    private SignalReport weakReport;
    private boolean weakAfterRecheck;   // a rescan started from the page comes back to it
    private Channel current, previous;
    private int serial = -1;
    private long zapPressUptime, firstFrameUptime;
    private boolean firstFrame;
    private int videoWidth, videoHeight;
    private float displayAspect;
    private Engine.Status lastStatus;
    private double lastSnr;
    private long lastBytes, rateStartNs;
    private double bitrate;
    private volatile boolean wantSignal, scanning, scanCancel;
    private volatile boolean monitoring;
    private int infoPage, infoOffset;
    private MuxView muxView;   // ATSC 1.0 Signal Info page 2
    private TextView infoTitle, infoHint;
    private SignalReport report;
    private volatile long lastZapUptime;
    private long backPressedUptime;

    // Views.
    private FrameLayout root, videoBox;
    private SurfaceView surfaceView;
    private View scrim;
    private LinearLayout banner, bannerChips, message, listPanel, infoPanel, menuPanel, menuItems, scanScreen, scanFound;
    private TextView bannerNumber, bannerName, bannerNow, bannerDetail, bannerClock, bannerSnr, entry, messageTitle, messageDetail,
            listCount, scanTitle, scanDetail, scanCount, scanHint, bannerSq;
    private ProgressBar messageSpinner, scanProgress;
    private Ui.SignalBars bannerBars;
    private ListView list;
    private ChannelAdapter adapter;
    // Remote-first controls: OK or → opens the bar (Guide, Channels, Interactive, Info, Settings).
    private boolean barOpen;
    private LinearLayout actions;
    private TextView actionGuide, actionApp, actionSettings, actionRecord, actionWatch, bannerHint;
    private Dvr dvr;
    private DvrView dvrView;
    private RecordingsView recordingsView;
    private WeakBroadcastView weakView;
    private BroadcastApps packages;      // broadcaster apps delivered over the air
    private View appsSetting, activitySetting;
    private boolean recordingsInset;          // the Recordings gallery shows live TV in its corner
    private Dvr.Recording playbackFrom;       // the gallery comes back to this recording after playback
    private RecordingPlayer playback;
    private PlaybackBar playbackBar;
    private ProgressBar bannerProgress;
    private BroadcasterApp app;
    private Channel appDismissed;
    private boolean guideInset;
    private float[] appScale;     // {scale%, x%, y%} from org.atsc.scale-position, null when full
    private float[] appScaleWanted;   // the app's last request, kept while it's put away with Back
    private final List<TextView[]> infoRows = new ArrayList<>();
    private final StringBuilder typed = new StringBuilder();
    private final java.text.DateFormat clockFormat = Ui.clockFormat();

    private final Runnable hideBanner = () -> { closeBar(); fade(banner, false); wantSignal = monitoring; };
    private final Runnable showScrim = () -> {
        scrim.animate().cancel();
        scrim.animate().alpha(current != null && current.isProtected ? 1f : 0.85f).setDuration(140).start();
    };
    private final Runnable showTuning = () -> showMessage(null, "Tuning…", true);
    private final Runnable checkSignal = this::checkSignal;
    private final Runnable commitEntry = this::commitEntry;
    private final Runnable tuneDeferred = () -> { if (current != null) surfTo(current, zapPressUptime); };
    private final Runnable tickClock = new Runnable() {
        @Override public void run() {
            bannerClock.setText(clockFormat.format(new Date()));
            String deint = Player.gpuDeinterlaceFormats();   // saved when the player learns something new
            if (!deint.equals(prefs.getString("gpuDeint", ""))) prefs.edit().putString("gpuDeint", deint).apply();
            Engine e;
            synchronized (engineLock) { e = engine; }
            dvr.tick(e, channels);
            ui.postDelayed(this, 10_000);
        }
    };

    // ------------------------------------------------------------ lifecycle

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        prefs = getSharedPreferences("tv", MODE_PRIVATE);
        Player.rememberGpuDeinterlace(prefs.getString("gpuDeint", ""));
        dvr = new Dvr(this, prefs, this);
        LanService.sync(this);
        LanServer.recordingsChanged = () -> ui.post(() -> { if (recordingsView != null) recordingsView.refresh(); });
        Internet.INSTANCE.enabled = prefs.getBoolean("internet", true);
        usb = getSystemService(UsbManager.class);
        channels = Channel.load(this);
        weak = WeakBroadcast.load(this);
        packages = new BroadcastApps(new java.io.File(getFilesDir(), "apps"));
        guide = new Guide(this);
        mapGuideServices();
        buildViews();
        setContentView(root);
        statusThread = new HandlerThread("x1-status");
        statusThread.start();
        statusHandler = new Handler(statusThread.getLooper());
        guideThread = new HandlerThread("x1-guide", android.os.Process.THREAD_PRIORITY_BACKGROUND);
        guideThread.start();
        guideHandler = new Handler(guideThread.getLooper());
    }

    @Override protected void onStart() {
        super.onStart();
        started = true;
        stockAvailable = watchIntent().resolveActivity(getPackageManager()) != null;
        IntentFilter f = new IntentFilter(ACTION_PERMISSION);
        f.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        registerReceiver(usbReceiver, f);
        hideSystemUi();
        statusHandler.post(pollStatus);
        guideHandler.post(drainGuide);
        ui.post(tickClock);
        openTuner();
    }

    @Override protected void onStop() {
        started = false;
        pendingWatch = null;
        internetView.close();
        app.stop(null);
        guideView.closed();
        if (guideView.getVisibility() == View.VISIBLE) closeGuide();
        cancelTuneCallbacks();
        clearEntry();
        unregisterReceiver(usbReceiver);
        statusHandler.removeCallbacks(pollStatus);
        guideHandler.removeCallbacks(drainGuide);
        guideHandler.post(() -> guide.saveIfDirty(true));
        ui.removeCallbacks(tickClock);
        scanCancel = true;
        stopPlayback(false);
        dvr.stop("X1 TV closed");
        closeTuner();
        super.onStop();
    }

    @Override protected void onResume() {
        super.onResume();
        // TV Settings can appear in a side panel without stopping this activity.
        if (returningFromSettings) {
            returningFromSettings = false;
            openTuner();
        }
    }

    @Override protected void onDestroy() {
        guideView.shutdown();
        statusThread.quitSafely();
        guideThread.quitSafely();
        worker.shutdown();
        super.onDestroy();
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(intent.getAction())) openTuner();
    }

    @Override public void onWindowFocusChanged(boolean focus) {
        super.onWindowFocusChanged(focus);
        if (focus) hideSystemUi();
    }

    private void hideSystemUi() {
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }

    // ------------------------------------------------------------ tuner

    private final BroadcastReceiver usbReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent intent) {
            UsbDevice d = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
            if (d == null || d.getVendorId() != VENDOR || d.getProductId() != PRODUCT) return;
            if (ACTION_PERMISSION.equals(intent.getAction())) {
                if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) openTuner();
                else showMessage("Tuner access needed", "Allow X1 TV to use the built-in tuner, then press OK.", false);
            } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(intent.getAction())) {
                TunerHub.lost();
                closeTuner();
                showMessage("Tuner disconnected", "The built-in tuner stopped responding.", false);
            }
        }
    };

    private UsbDevice findTuner() {
        for (UsbDevice d : usb.getDeviceList().values())
            if (d.getVendorId() == VENDOR && d.getProductId() == PRODUCT) return d;
        return null;
    }

    /** The RF the LAN may share while X1 TV is on screen: the live channel's; 0 during scans and signal pages. */
    private int sharedRf() {
        Channel c = current;
        if (scanning || pendingWatch != null || c == null || !c.playable() || c.broadband()) return 0;
        return tunedRf == c.rf ? c.rf : 0;
    }

    private void openTuner() {
        if (!started || engine != null || opening || pendingWatch != null) return;
        Engine shared = TunerHub.adopt(this::sharedRf);   // the LAN server has it open: no USB reopen
        if (shared != null) {
            onTunerOpened(shared, TunerHub.connection(), null);
            return;
        }
        tunerBusy = false;
        UsbDevice device = findTuner();
        if (device == null) {
            showMessage("No tuner found", "The built-in ATSC tuner is not on the USB bus.", false);
            return;
        }
        if (!usb.hasPermission(device)) {
            if (permissionAsked) return;
            permissionAsked = true;
            int flags = PendingIntent.FLAG_ONE_SHOT | PendingIntent.FLAG_CANCEL_CURRENT;
            if (Build.VERSION.SDK_INT >= 31) flags |= PendingIntent.FLAG_MUTABLE;
            usb.requestPermission(device, PendingIntent.getBroadcast(this, 1,
                    new Intent(ACTION_PERMISSION).setPackage(getPackageName()), flags));
            return;
        }
        opening = true;
        long t0 = SystemClock.uptimeMillis();
        worker.execute(() -> {
            UsbDeviceConnection conn = null;
            Engine e = null;
            String[] error = new String[1];
            for (int attempt = 0; attempt < 6 && e == null && started && pendingWatch == null; attempt++) {
                if (attempt > 0) SystemClock.sleep(attempt == 1 ? 150 : 300);
                if (!started || pendingWatch != null) break;
               conn = usb.openDevice(device);
                if (conn == null) { error[0] = "Android refused to open the tuner."; break; }
                com.adth.driver.endeavoursl3000.Endeavour.attachUsb(device, conn);
                error[0] = null;
                e = Engine.open(conn.getFileDescriptor(), error);

                if (e != null) break;
                conn.close();
                conn = null;
                if (error[0] == null || !error[0].contains("code -6)")) break;
                // Only after a second USB_BUSY. The optional developer-session
                // helper checks the sender and foreground activity independently.
                if (attempt == 1 && started && pendingWatch == null)
                    Log.i("X1Tuner", "release " + SystemClock.elapsedRealtime());
            }
            final Engine opened = e;
            final UsbDeviceConnection openedConn = conn;
            Log.i(TAG, "tuner open " + (opened != null) + " in " + (SystemClock.uptimeMillis() - t0) + " ms");
            ui.post(() -> onTunerOpened(opened, openedConn, error[0]));
        });
    }

    private void onTunerOpened(Engine e, UsbDeviceConnection conn, String error) {
        opening = false;
        if (!started || pendingWatch != null) {
            if (e != null) {
                Runnable release = () -> { e.close(); conn.close(); };
                if (worker.isShutdown()) release.run();
                else worker.execute(release);
            }
            if (pendingWatch != null) launchAfterRelease(pendingWatch);
            return;
        }
        if (e == null) {
            if (stockAvailable && error != null && error.contains("code -6)")) {
                tunerBusy = true;
                showBusyHelp();
                return;
            }
            showMessage("The tuner is busy", "Another app is using the tuner. Close Live TV, then press OK to try again."
                    + (error != null && !error.isEmpty() ? "\n" + error : ""), false);
            return;
        }
        synchronized (engineLock) {
            engine = e;
            connection = conn;
        }
        TunerHub.opened(e, conn, this::sharedRf);
        hideMessage();
        if (channels.isEmpty()) {
            startScan();
            return;
        }
        Channel start = find(prefs.getString("last", ""));
        if (start == null || !start.playable()) start = firstPlayable();
        if (current != null && (current.playable() || current.broadband()) && channels.contains(current)) start = current;
        if (start != null) tune(start, SystemClock.uptimeMillis());
    }

    private void closeTuner() {
        if (dvr.recording()) dvr.stop("Tuner closed");
        stopBroadband();
        Engine e;
        UsbDeviceConnection conn;
        synchronized (engineLock) {
            e = engine;
            conn = connection;
            engine = null;
            connection = null;
        }
        serial = -1;
        report = null;
        lastStatus = null;
        if (e == null) return;
        Player ending = player;
        player = null;
        boolean force = pendingWatch != null;   // the stock app needs the tuner itself
        worker.execute(() -> {
            if (ending != null) ending.release();
            if (!TunerHub.appReleasing(force)) return;   // LAN streams keep it open
            e.close();
            conn.close();
        });
    }

    // ------------------------------------------------------------ surface and player

    @Override public void surfaceCreated(SurfaceHolder holder) {
        surface = holder;
        createPlayer();
    }

    @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        if (player != null) player.surfaceResized();   // the GPU deinterlacer's picture, at the new size
    }

    @Override public void surfaceDestroyed(SurfaceHolder holder) {
        stopPlayback(false);
        surface = null;
        if (player != null) { player.release(); player = null; }
    }

    private void createPlayer() {
        if (player != null || surface == null || engine == null) return;
        // Developer aid: screencap cannot see the video plane, so this shows the UI alone.
        if (getIntent().getBooleanExtra("ui_only", false)) return;
        player = new Player(engine, surface.getSurface(), this);
        if (serial > 0 && current != null) player.expect(serial, current.hasVideo());
        if (captions != null && captions.choice() != null && captions.choice().imsc) player.readCaptions(true);
    }

    @Override public void onFirstFrame(int s) {
        long now = SystemClock.uptimeMillis();
        ui.post(() -> {
            if (s != serial || firstFrame) return;
            firstFrame = true;
            applyTrackChoices();
            firstFrameUptime = now;
            ui.removeCallbacks(showScrim);
            ui.removeCallbacks(showTuning);
            scrim.animate().cancel();
            scrim.animate().alpha(0f).setDuration(90).start();
            hideMessage();
            Engine.Status st = engine != null ? engine.status(false) : null;
            Log.i(TAG, String.format(Locale.US, "zap %s %s: button to picture %d ms (%s, tuned %d, keyframe %d ms)",
                    current.numberLabel(), current.name, now - zapPressUptime,
                    st == null ? "?" : st.sameMultiplex ? "same mux" : "retune", st == null ? 0 : st.msTuned,
                    st == null ? 0 : st.msVideo));
            updateBannerDetail();
            updateInfo();
            maybeStartApp();
        });
    }

    private int scanSerial = -1;
    private boolean progressiveScan;

    @Override public void onScan(int s, boolean progressive) {
        Log.i(TAG, "video scan: " + (progressive ? "progressive" : "interlaced") + " (from the stream)");
        ui.post(() -> {
            scanSerial = s;
            progressiveScan = progressive;
            updateBannerChips();
            updateInfo();
        });
    }

    // What the stream itself says (Player): its picture size, the codecs playing, and what can't play.
    private int streamSerial = -1, streamWidth, streamHeight, videoRefusedSerial = -1;
    private int videoCodecSerial = -1, audioCodecSerial = -1;
    private String videoCodecNow = "", audioCodecNow = "";

    @Override public void onStreamSize(int s, int codec, int width, int height) {
        Log.i(TAG, "stream size " + width + "×" + height);
        ui.post(() -> { streamSerial = s; streamWidth = width; streamHeight = height; updateBannerChips(); updateInfo(); });
    }

    @Override public void onCodec(int s, int kind, String label) {
        ui.post(() -> {
            if (kind == Engine.VIDEO) { videoCodecSerial = s; videoCodecNow = label; }
            else { audioCodecSerial = s; audioCodecNow = label; }
            updateBannerChips();
            updateInfo();
        });
    }

    private int hdrSerial = -1;
    private String hdrNow = "";

    @Override public void onHdr(int s, String label) {
        ui.post(() -> { hdrSerial = s; hdrNow = label; updateBannerChips(); updateInfo(); });
    }

    // A protected channel this app doesn't play itself: its badges come from the media headers
    // its multiplex carries in the clear (Engine.headers), read while it stays tuned there.
    private Channel headersFor;
    private String headerVideo = "", headerRes = "", headerHdr = "", headerAudio = "";
    private int headerReads;
    private final Runnable readHeaders = this::readHeaders;

    private void startHeaders(Channel c) {
        ui.removeCallbacks(readHeaders);
        headersFor = c.standard == 3 ? c : null;
        headerVideo = headerRes = headerHdr = headerAudio = "";
        headerReads = 0;
        if (headersFor != null) ui.postDelayed(readHeaders, 500);
    }

    private void readHeaders() {
        Channel c = current;
        Engine e = engine;
        if (c == null || e == null || c != headersFor) return;
        byte[] v = e.headers(c, Engine.VIDEO), a = e.headers(c, Engine.AUDIO);
        if (v != null && v.length > 1) {
            int codec = v[0] & 0xff;
            java.nio.ByteBuffer b = java.nio.ByteBuffer.wrap(v, 1, v.length - 1).slice();
            headerVideo = Player.VideoSupport.codecName(codec);
            String hdr = codec == Engine.CODEC_HEVC ? Player.Hdr.hevc(b, b.limit()) : null;
            headerHdr = hdr == null ? "" : hdr;
            int[] size = Player.VideoSupport.size(codec, b, b.limit());
            int prog = codec == Engine.CODEC_HEVC ? Player.hevcProgressive(b, b.limit()) : -1;
            headerRes = size == null ? "" : resolutionLabel(size[0], size[1], prog < 0 ? "" : prog == 1 ? "p" : "i");
        }
        if (a != null && a.length > 1) {
            int codec = a[0] & 0xff;
            byte[] cfg = java.util.Arrays.copyOfRange(a, 1, a.length);
            java.nio.ByteBuffer none = java.nio.ByteBuffer.allocate(0);
            String ch = Player.AudioConfig.channels(codec, cfg, none, 0);
            headerAudio = Player.AudioConfig.label(codec, cfg, none, 0) + (ch.isEmpty() ? "" : " " + ch);
        }
        updateBannerChips();
        // Every second until both are in, then every 10 s: programs change between SDR and HDR.
        boolean both = v != null && a != null;
        if (both || ++headerReads < 30) ui.postDelayed(readHeaders, both ? 10_000 : 1000);
    }

    private boolean badgesFromHeaders() {
        return current != null && current == headersFor && current.isProtected && !current.playable();
    }

    /** HDR10, HLG...: what the playing stream signals, "" for SDR or unknown. */
    private String hdrLabelNow() { return hdrSerial == serial ? hdrNow : ""; }

    @Override public void onUnsupported(int s, String why) {
        ui.post(() -> { if (s == serial) { videoRefusedSerial = s; showMessage("This channel's video can't play here", why, false); } });
    }

    @Override public void onAudioUnsupported(int s, String why) {
        ui.post(() -> { if (s == serial) { audioCodecSerial = s; audioCodecNow = why.replace(" sound isn't supported on this box", " (not supported)"); updateBannerChips(); } });
    }

    // ATSC 1.0: the PMT's stream type names the codec (MPEG-1 vs MPEG-2 share a decoder). The live
    // report fills in what signalling can't say: ATSC 3.0 tracks, unknown types, the AAC profile,
    // MP2 vs MP3, DTS vs DTS-HD, sound the box can't play.
    private String videoLabelNow() {
        boolean live = videoCodecSerial == serial && !videoCodecNow.isEmpty();
        String signalled = current.videoLabel();
        return live && (current.standard == 3 || signalled.isEmpty()) ? videoCodecNow : signalled;
    }

    private String audioLabelNow() {
        return audioCodecSerial == serial && !audioCodecNow.isEmpty() ? audioCodecNow : current.audioLabel();
    }

    @Override public void onVideoSize(int width, int height) {
        ui.post(() -> {
            videoWidth = width;
            videoHeight = height;
            fitVideo();
            updateBannerChips();
        });
    }

    @Override public void onAspect(float aspect) {
        ui.post(() -> {
            displayAspect = aspect;
            fitVideo();
        });
    }

    @Override public void onPlaying(int s, boolean withAudio) {
        ui.post(() -> {
            if (s != serial || current == null) return;
            if (!current.hasVideo()) {
                ui.removeCallbacks(showTuning);
                showMessage(current.name, "Audio service", false);
            }
        });
    }

    private void fitVideo() {
        int w = root.getWidth(), h = root.getHeight();
        if (w == 0 || h == 0) return;
        // 16:9 by default: many SD feeds are flagged 4:3 although the picture is widescreen.
        float aspect = fill169() ? 16f / 9 : displayAspect > 0 ? displayAspect
                : videoHeight > 0 ? (float) videoWidth / videoHeight : 16f / 9;
        int vw = w, vh = Math.round(w / aspect);
        if (vh > h) { vh = h; vw = Math.round(h * aspect); }
        int gravity = Gravity.CENTER, left = 0, top = 0;
        if (guideInset) {   // The guide shows live TV in its upper-left corner.
            android.graphics.RectF r = guideView.videoInset();
            vw = Math.round(r.width());
            vh = Math.round(r.height());
            left = Math.round(r.left);
            top = Math.round(r.top);
            gravity = Gravity.TOP | Gravity.START;
        } else if (recordingsInset) {   // The Recordings gallery keeps live TV in its upper-right corner.
            android.graphics.RectF r = recordingsView.videoInset();
            vw = Math.round(r.width());
            vh = Math.round(r.height());
            left = Math.round(r.left);
            top = Math.round(r.top);
            gravity = Gravity.TOP | Gravity.START;
        } else if (appScale != null) {   // The broadcaster app asked for a smaller picture at a position.
            vw = Math.round(w * appScale[0] / 100f);
            vh = Math.round(h * appScale[0] / 100f);
            left = Math.round(w * appScale[1] / 100f);
            top = Math.round(h * appScale[2] / 100f);
            gravity = Gravity.TOP | Gravity.START;
        }
        FrameLayout.LayoutParams p = (FrameLayout.LayoutParams) surfaceView.getLayoutParams();
        if (p.width == vw && p.height == vh && p.gravity == gravity && p.leftMargin == left && p.topMargin == top) return;
        p.width = vw;
        p.height = vh;
        p.gravity = gravity;
        p.leftMargin = left;
        p.topMargin = top;
        surfaceView.setLayoutParams(p);
        if (captions != null) captions.setLayoutParams(new FrameLayout.LayoutParams(p));   // over the picture
    }

    // ------------------------------------------------------------ tuning

    private void cancelTuneCallbacks() {
        ui.removeCallbacks(readHeaders);
        ui.removeCallbacks(tuneDeferred);
        ui.removeCallbacks(showScrim);
        ui.removeCallbacks(showTuning);
        ui.removeCallbacks(checkSignal);
    }

    private Intent watchIntent() {
        return new Intent(WATCH).setPackage(STOCK_TV);
    }

    private void showBusyHelp() {
        if (!tunerBusy || anyPanelOpen() || pendingWatch != null) return;
        showMessage("The tuner is in use",
                "If GTMedia still holds the tuner, press → for app info, choose Force stop, then Back."
                + "\nOK  Retry    ·    →  App info", false);
    }

    private void openStockSettings() {
        Intent details = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + STOCK_TV));
        // This firmware offers both phone and TV Settings. Prefer the remote-friendly one.
        try {
            startActivity(details.setPackage("com.android.tv.settings"));
            returningFromSettings = true;
        } catch (android.content.ActivityNotFoundException | SecurityException unavailable) {
            try {
                startActivity(details.setPackage(null));
                returningFromSettings = true;
            } catch (android.content.ActivityNotFoundException | SecurityException ignored) {
                Toast.makeText(this, "Open Settings → Apps → Live TV.", Toast.LENGTH_LONG).show();
            }
        }
    }

    @Override public boolean canWatch(Channel c) {
        return c.hasWatchTarget();
    }

    @Override public void onBroadcasterApp(Channel c) {
        String entry = c == null ? null : appEntry(c);
        if (c == null || entry == null) {
            if (!Internet.INSTANCE.enabled) return;   // Offline: internet-only apps aren't mentioned at all
            Toast.makeText(this, c != null && c.standard == 3 ? "This station hasn't announced a broadcast app yet."
                    : "Broadcast apps are on ATSC 3.0 channels.", Toast.LENGTH_SHORT).show();
            return;
        }
        if (guideView.getVisibility() == View.VISIBLE) closeGuide();
        if (c != current) { tune(c, SystemClock.uptimeMillis()); if (!c.playable()) hideMessage(); }
        closePanels();
        closeBar();
        fade(banner, false);
        appDismissed = null;
        if (app.channel() != c) app.start(c, entry, BroadcasterApp.serviceId(c, guide.station(c.numberLabel(), true)));
        app.focus(true);
        appScale = appScaleWanted;   // back where it was, if it had been put away
        fitVideo();
        // The page draws nothing until it reaches the receiver API: say so, and say if it never does.
        if (app.connected()) return;
        appOpening = c;
        showMessage("Starting " + (c.name.isEmpty() ? "the" : c.name + "'s") + " broadcast app", "Back returns to TV", true);
        ui.removeCallbacks(appWatchdog);
        ui.postDelayed(appWatchdog, 12_000);
    }

    private Channel appOpening;
    private final Runnable appWatchdog = () -> {
        if (appOpening == null || app.channel() != appOpening) return;
        appOpening = null;
        closeApp();
        showMessage("The broadcast app didn't start", "The station's app page didn't connect to X1 TV. Try again in a moment.", false);
        ui.postDelayed(() -> { if ("The broadcast app didn't start".contentEquals(messageTitle.getText())) hideMessage(); }, 6000);
    };

    @Override public void onAppHidden() {
        hideApp();   // TV takes the remote back; choosing Broadcast App calls the app up again
    }

    @Override public void onAppConnected() {
        if (appOpening == null) return;
        appOpening = null;
        ui.removeCallbacks(appWatchdog);
        ui.postDelayed(() -> { if (messageSpinner.getVisibility() == View.VISIBLE) hideMessage(); }, 1500);
    }

    /**
     * The channel's broadcaster app, if X1 TV can run it now: an internet (unicast) entry page while
     * Internet services are on, else one delivered over the air whose package has arrived. With
     * Internet services off, an internet-only app is as if it weren't signaled at all.
     */
    private String appEntry(Channel c) {
        if (c == null || c.standard != 3) return null;
        Guide.Station st = guide.station(c.numberLabel(), true);
        if (st == null) return null;
        if (Internet.INSTANCE.enabled) {
            String bband = BroadcasterApp.entryFor(st);
            if (bband != null) return bband;
        }
        return packages.entry(st);
    }

    @Override public boolean hasApp(Channel c) { return appEntry(c) != null; }

    /** Channels to list: internet-only ones only while Internet services are on (or their app came over the air). */
    private List<Channel> listed() {
        if (Internet.INSTANCE.enabled) return channels;
        List<Channel> out = new ArrayList<>();
        for (Channel c : channels) if (!c.internetOnly() || (c.category == 3 && appEntry(c) != null)) out.add(c);
        return out;
    }

    /** Channels hidden from the guide and from channel up/down (held OK in Channels). Number keys still reach them. */
    private boolean isHidden(Channel c) {
        return prefs.getStringSet("hidden", java.util.Collections.emptySet()).contains(c.key());
    }

    private void toggleHidden(Channel c) {
        java.util.Set<String> hidden = new java.util.HashSet<>(prefs.getStringSet("hidden", java.util.Collections.emptySet()));
        if (!hidden.remove(c.key())) hidden.add(c.key());
        prefs.edit().putStringSet("hidden", hidden).apply();
    }

    /** The guide's rows: the listed channels the viewer hasn't hidden (all of them if every one is hidden). */
    private List<Channel> guideListed() {
        List<Channel> out = new ArrayList<>();
        for (Channel c : listed()) if (!isHidden(c)) out.add(c);
        return out.isEmpty() ? listed() : out;
    }

    private boolean fill169() { return prefs.getBoolean("fill169", true); }
    private boolean appsAuto() { return prefs.getBoolean("appsAuto", true); }

    /** Starts the current channel's broadcaster app in the background (no remote) when allowed. */
    private void maybeStartApp() {
        Channel c = current;
        if (c == null || !started || scanning || !appsAuto() || appDismissed == c
                || app.channel() == c || c.standard != 3) return;
        String entry = appEntry(c);
        Guide.Station st = guide.station(c.numberLabel(), true);
        // Apps pick their content by the SLT's globalServiceID: give the SLT a few seconds to arrive.
        if (entry != null && (st == null || st.globalId.isEmpty()) && SystemClock.uptimeMillis() - firstFrameUptime < 8000) {
            ui.removeCallbacks(startAppLater);
            ui.postDelayed(startAppLater, 8000 - (SystemClock.uptimeMillis() - firstFrameUptime));
            return;
        }
        if (entry != null) app.start(c, entry, BroadcasterApp.serviceId(c, st));
        updateActions();
    }

    private final Runnable startAppLater = this::maybeStartApp;

    /** Keeps a running app's service identity current as signaling arrives. */
    private void refreshAppService() {
        Channel c = app.channel();
        if (c != null) app.updateService(BroadcasterApp.serviceId(c, guide.station(c.numberLabel(), true)));
    }

    @Override public void onAppScale(double scale, double x, double y) {
        appScaleWanted = scale >= 100 || scale <= 0 ? null
                : new float[]{(float) scale, (float) Math.max(0, Math.min(100 - scale, x)), (float) Math.max(0, Math.min(100 - scale, y))};
        appScale = app.shown() ? appScaleWanted : null;
        fitVideo();
    }

    @Override public boolean onAppAcquire(String serviceId) {
        for (Channel c : channels)
            if (c.standard == 3 && BroadcasterApp.serviceId(c, guide.station(c.numberLabel(), true)).equals(serviceId)) {
                requestTune(c, SystemClock.uptimeMillis());
                return true;
            }
        return false;
    }

    @Override public void onAppClosed(String reason) {
        appScale = appScaleWanted = null;
        fitVideo();
        if (reason != null) Toast.makeText(this, reason, Toast.LENGTH_SHORT).show();
    }

    private void closeApp() {
        appOpening = null;
        ui.removeCallbacks(appWatchdog);
        if (messageSpinner.getVisibility() == View.VISIBLE) hideMessage();
        appDismissed = app.channel();
        app.stop(null);
        appScale = appScaleWanted = null;
        fitVideo();
    }

    /** Back from a broadcast app: TV gets the remote and the full picture; the app keeps running out of sight. */
    private void hideApp() {
        appOpening = null;
        ui.removeCallbacks(appWatchdog);
        if (messageSpinner.getVisibility() == View.VISIBLE) hideMessage();
        app.hide();
        appScale = null;
        fitVideo();
        updateActions();
    }

    // Only explicit remote selections can change apps. Startup, scans and resume
    // always use tune() to avoid opening Live TV again when the user comes back.
    /**
     * Surfing onto a channel that is only a broadcaster's app: it waits for OK instead of opening,
     * so Up/Down keep going past it (an app that opened took the remote and stopped the surfing).
     * The guide, the list and the Red key still open it straight away.
     */
    private Channel appPrompt;

    private boolean promptApp(Channel c, long pressUptime) {
        if (!started || scanning || pendingWatch != null || c.category != 3 || !c.internetOnly() || appEntry(c) == null) return false;
        tune(c, pressUptime);
        if (current != c) return true;   // not tuned (the tuner is on a recording's channel)
        appPrompt = c;
        if (broadband == null) showMessage(c.name.isEmpty() ? "Broadcast app" : c.name,
                "This channel is a broadcaster's app. Press OK to open it.", false);
        return true;
    }

    private void requestTune(Channel c, long pressUptime) {
        if (!started || scanning || pendingWatch != null) return;
        if (c.category == 3 && c.internetOnly() && appEntry(c) != null) {
            onBroadcasterApp(c);   // An app-based service: the app is the channel.
            return;
        }
        // A protected service plays in GTMedia Live TV, but only on OK: tune() offers it.
        tune(c, pressUptime);
    }

    private void handoff(Channel c) {
        if (!started || scanning || pendingWatch != null) return;
        cancelTuneCallbacks();
        clearEntry();
        closePanels();
        fade(banner, false);
        current = find(prefs.getString("last", ""));
        if (!stockAvailable) {
            Toast.makeText(this, "Enable GTMedia Live TV for this service.", Toast.LENGTH_LONG).show();
            return;
        }
        previous = pendingWatch = c;
        showMessage("Opening GTMedia Live TV", c.numberLabel() + "  " + c.name, true);
        if (opening) return;  // onTunerOpened will release the newly acquired device.
        closeTuner();
        launchAfterRelease(c);
    }

    private void launchAfterRelease(Channel c) {
        // The single worker finishes the decoder, native engine and USB close
        // before the stock app tries to claim the X1's only tuner.
        worker.execute(() -> ui.post(() -> {
            if (pendingWatch != c || !started || isFinishing()) return;
            // 2.35a ignores station extras on a reused activity. Start a fresh
            // GTMedia task, leaving X1 TV's own task and channel list intact.
            Intent watch = watchIntent()
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK)
                    .putExtra("activityLaunch", 2).putExtra("selectTripIds", c.watchTriplet());
            try {
                Log.i(TAG, "Watch " + c + " " + c.watchTriplet());
                startActivity(watch);
                Internet.INSTANCE.handoff(c.numberLabel() + " " + c.name);
            } catch (android.content.ActivityNotFoundException | SecurityException ex) {
                Log.w(TAG, "GTMedia Watch unavailable", ex);
                pendingWatch = null;
                stockAvailable = false;
                Toast.makeText(this, "Could not open GTMedia Live TV.", Toast.LENGTH_LONG).show();
                openTuner();
            }
        }));
    }

    private void tune(Channel c, long pressUptime) {
        appPrompt = null;
        Dvr.Session rec = dvr.current();
        if (rec != null && !Engine.sameMultiplex(rec.channel, c)) {   // one tuner: stay on the recording's RF
            Toast.makeText(this, "Recording " + rec.channel.numberLabel() + " " + rec.channel.name + ": only channels on RF "
                    + rec.channel.rf + " until it ends. Stop it from Recordings.", Toast.LENGTH_LONG).show();
            return;
        }
        stopBroadband();
        cancelTuneCallbacks();
        if (app.channel() != null && app.channel() != c) { app.stop(null); appScale = appScaleWanted = null; fitVideo(); }
        if (appDismissed != c) appDismissed = null;
        if (c != current) {
            if (current != null) previous = current;
            current = c;
        }
        if (c.playable()) {
            prefs.edit().putString("last", c.key()).apply();
            tunedRf = c.rf;
        }
        boolean online = c.broadband() && Internet.INSTANCE.enabled;
        if (online) tunedRf = c.rf;
        zapPressUptime = pressUptime;
        lastZapUptime = SystemClock.uptimeMillis();
        firstFrame = false;
        displayAspect = 0;
        lastStatus = null;
        report = null;
        infoPage = infoOffset = 0;
        if (muxView != null) muxView.reset();
        lastSnr = 0;
        lastBytes = 0;
        bitrate = 0;
        showBanner();
        if (adapter != null) adapter.notifyDataSetChanged();
        if (engine == null) {
            if (tunerBusy) {
                closePanels();
                openTuner();
            }
            return;   // Tuned as soon as the tuner opens.
        }
        if (!c.playable() && !online) {
            // A protected channel plays only in GTMedia, but its multiplex still carries the guide,
            // station logos and artwork links: listen for those (no picture or sound) while the prompt shows.
            if (c.isProtected) { engine.harvest(c); tunedRf = c.rf; startHeaders(c); }
            else engine.stop();
            serial = -1;
            showScrim.run();
            if (c.hasWatchTarget()) showMessage("Protected channel", stockAvailable
                    ? "Hold OK or press Green to watch " + c.numberLabel() + " " + c.name + " in the GTMedia app.\nOK  Guide & More" : "Enable GTMedia Live TV for this service.", false);
            else if (c.isProtected) showMessage("Protected channel", "No supported over-the-air service was found.", false);
            else if (c.internetOnly()) showMessage("Internet channel", !Internet.INSTANCE.enabled
                    ? "Turn on Internet services in Menu." : "No supported broadcast manifest for this service.", false);
            else showMessage("Not available", c.numberLabel() + " " + c.name + " is not carried over the air.", false);
            return;
        }
        hideMessage();
        serial = engine.select(c);
        newChannelTracks();
        if (online) startBroadband(c, serial);
        if (player != null) player.expect(serial, c.hasVideo());
        else createPlayer();
        ui.postDelayed(showScrim, 160);
        ui.postDelayed(showTuning, 1200);
        ui.postDelayed(checkSignal, online ? 8000 : 4000);
    }

    private void stopBroadband() {
        LiveDash old = broadband;
        broadband = null;
        if (old != null) old.stop();
    }

    private void startBroadband(Channel c, int selection) {
        dashService = c.number;
        LiveDash stream = new LiveDash(new LiveDash.Output() {
            @Override public boolean push(int kind, byte[] init, byte[] data) {
                synchronized (engineLock) {
                    return engine != null && !Thread.currentThread().isInterrupted()
                            && engine.broadband(selection, c.number, kind, init, data) > 0;
                }
            }
            @Override public void status(String text) {
                ui.post(() -> {
                    if (serial == selection && current == c && broadband != null && !firstFrame)
                        showMessage(c.name, text, false);
                });
            }
        });
        broadband = stream;
        guideHandler.post(() -> {
            String key = c.rf + "/" + c.number;
            Long time = manifestTimes.get(key);
            long age = time == null ? Long.MAX_VALUE : SystemClock.elapsedRealtime() - time;
            if (broadband == stream && age < 28000)
                stream.update(manifests.get(key).data, age);
        });
        stream.start();
    }

    /** Next or previous channel. Held keys move the banner and tune once the key settles. */
    private void surf(int direction, KeyEvent event) {
        List<Channel> ring = surfable();
        if (ring.isEmpty()) return;
        int at = current == null ? -1 : ring.indexOf(current);
        if (at < 0) at = direction > 0 ? -1 : 0;
        Channel next = ring.get(Math.floorMod(at + direction, ring.size()));
        if (event.getRepeatCount() > 0) {
            if (current != null) previous = current;
            current = next;
            zapPressUptime = event.getEventTime();
            showBanner();
            ui.removeCallbacks(tuneDeferred);
            ui.postDelayed(tuneDeferred, 300);
            return;
        }
        surfTo(next, event.getEventTime());
    }

    /** Surfing stops on a protected channel and offers GTMedia Live TV (OK), as every pick does. */
    private void surfTo(Channel c, long pressUptime) {
        if (promptApp(c, pressUptime)) return;
        requestTune(c, pressUptime);
    }

    private List<Channel> surfable() {
        List<Channel> out = new ArrayList<>();
        for (Channel c : channels) if (!isHidden(c) && (c.playable() || canWatch(c)
                || (Internet.INSTANCE.enabled && c.broadband()) || (c.category == 3 && appEntry(c) != null))) out.add(c);
        return out.isEmpty() ? channels : out;
    }

    private Channel firstPlayable() {
        for (Channel c : channels) if (c.playable()) return c;
        return channels.isEmpty() ? null : channels.get(0);
    }

    private Channel find(String key) {
        for (Channel c : channels) if (c.key().equals(key)) return c;
        return null;
    }

    private void checkSignal() {
        if (firstFrame || current == null) return;
        if (videoRefusedSerial == serial) return;      // Its message (onUnsupported) says why there is no picture.
        Engine.Status s = lastStatus;
        if (s != null && !s.locked) showMessage("No signal", "RF " + current.rf + " (" + current.hz / 1000000
                + " MHz) is not locking. Check the antenna or rescan.", false);
        else if (broadband != null) showMessage("Internet video", "Waiting for the broadcast DASH timeline and internet media.", true);
        else if (current.hasVideo()) showMessage("Waiting for video", "Locked to RF " + current.rf
                + ", but no picture has arrived yet.", true);
    }

    // ------------------------------------------------------------ status

    private final Runnable pollStatus = new Runnable() {
        private long lastSignal;

        @Override public void run() {
            Engine.Status s = null;
            long now = SystemClock.uptimeMillis();
            boolean detail = monitoring;
            boolean signal = wantSignal && now - lastZapUptime > (detail ? 300 : 1200)
                    && now - lastSignal >= (detail ? 225 : 1000);
            synchronized (engineLock) {
                if (engine != null && !scanning) s = engine.status(signal, signal && detail);
            }
            if (signal && s != null) lastSignal = now;
            if (s != null) {
                Engine.Status status = s;
                ui.post(() -> onStatus(status));
            }
            if (started) statusHandler.postDelayed(this, detail ? 250 : 500);
        }
    };

    // ------------------------------------------------------------ guide

    /** Pulls delivered files (ESG, PSIP, SLS, LLS) from the engine into the guide, off the UI thread. */
    private final Runnable drainGuide = new Runnable() {
        @Override public void run() {
            boolean changed = false;
            long until = SystemClock.uptimeMillis() + 150;
            while (SystemClock.uptimeMillis() < until) {
                Engine.Delivered d;
                synchronized (engineLock) {
                    d = engine != null ? engine.nextObject() : null;
                }
                if (d == null) break;
                if (d.name.startsWith("sls/") && d.data.length <= 262144
                        && (d.type.contains("dash+xml") || d.name.endsWith(".mpd"))) {
                    String key = d.rf + "/" + d.service;
                    if (manifests.size() >= 48 && !manifests.containsKey(key)) { manifests.clear(); manifestTimes.clear(); }
                    manifests.put(key, d);
                    manifestTimes.put(key, SystemClock.elapsedRealtime());
                    LiveDash stream = broadband;
                    if (stream != null && d.rf == tunedRf && d.service == dashService) stream.update(d.data);
                }
                if (d.name.equals("lls/4")) {
                    String[] alert = Guide.alert(new String(d.data, java.nio.charset.StandardCharsets.UTF_8));
                    if (alert != null) ui.post(() -> showAlert(alert[0], alert[1]));
                    continue;
                }
                if (d.name.startsWith("file/")) {
                    String ch = guide.channelFor(d.rf, d.service), file = d.name.substring(d.name.indexOf('/', 5) + 1);
                    if (ch != null && packages.offer(ch, guide.station(ch, true), file, d.type, d.data)) {
                        ui.post(() -> { updateActions(); updateSettings(); maybeStartApp(); });
                        changed = true;
                        continue;
                    }
                }
                changed |= guide.ingest(d.rf, d.service, d.name, d.type, d.data);
            }
            guide.saveIfDirty(false);
            if (changed) {
                ui.removeCallbacks(onGuideChanged);
                ui.postDelayed(onGuideChanged, 250);
            }
            if (started) guideHandler.postDelayed(this, 400);
        }
    };

    private final Runnable onGuideChanged = () -> {
        if (guideView.getVisibility() == View.VISIBLE) guideView.refresh();
        if (banner.getVisibility() == View.VISIBLE) { updateBannerNow(); updateActions(); }
        refreshAppService();
        if (firstFrame) maybeStartApp();
        if (listPanel.getVisibility() == View.VISIBLE) adapter.notifyDataSetChanged();
    };

    private void mapGuideServices() {
        for (Channel c : channels) if (c.standard == 3) guide.mapService(c.rf, c.number, c.numberLabel());
    }

    private void showAlert(String title, String text) {
        Log.i(TAG, "emergency alert: " + title);
        if (guideView.getVisibility() == View.VISIBLE) closeGuide();
        showMessage(title, text, false);
        ui.postDelayed(() -> { if (title.contentEquals(messageTitle.getText())) hideMessage(); }, 30_000);
    }

    private void openGuide() {
        if (channels.isEmpty()) { openMenu(); return; }
        closeBar();
        fade(listPanel, false);
        fade(menuPanel, false);
        fade(infoPanel, false);
        monitoring = wantSignal = false;
        fade(banner, false);
        hideMessage();
        guideView.open(guideListed(), current);
        guideView.animate().cancel();
        guideView.setAlpha(1f);
        guideView.setTranslationY(0);
        guideView.setVisibility(View.VISIBLE);   // No slide: the hole must line up with the picture.
        guideInset = true;
        fitVideo();
        guideView.requestFocus();
    }

    private void closeGuide() {
        guideView.closed();
        guideInset = false;
        fitVideo();
        guideView.setVisibility(View.GONE);
    }

    @Override public void onGuideTune(Channel c) {
        closeGuide();
        if (c != current || c.isProtected || c.internetOnly() || engine == null) requestTune(c, SystemClock.uptimeMillis());
        else showBanner();
    }

    @Override public void onGuideClose() {
        closeGuide();
        if (tunerBusy) ui.postDelayed(this::showBusyHelp, 200);
    }

    /** Title line (the show, else the channel), its times and progress, and what's next. */
    private void updateBannerNow() {
        if (current == null) return;
        long now = System.currentTimeMillis() / 1000;
        Guide.Program p = guide.now(current.numberLabel(), current.standard == 3, now),
                n = guide.next(current.numberLabel(), current.standard == 3, now);
        String name = current.name.isEmpty() ? "Channel " + current.numberLabel() : current.name;
        bannerNow.setText(p != null && !p.title.isEmpty() ? p.title : name);
        bannerNumber.setText(current.numberLabel() + "  ·  " + name);
        java.text.DateFormat f = clockFormat;
        android.text.SpannableStringBuilder b = new android.text.SpannableStringBuilder();
        if (p != null) b.append("·   ").append(f.format(new Date(p.start * 1000))).append(" – ").append(f.format(new Date(p.end * 1000)));
        if (n != null) {
            if (b.length() == 0) b.append("·");
            if (b.length() > 0) b.append("   ·   ");
            int at = b.length();
            b.append("Next  ");
            b.setSpan(new android.text.style.ForegroundColorSpan(Ui.TEXT), at, b.length(), 0);
            b.append(n.title);
        }
        bannerName.setText(b);
        bannerName.setVisibility(b.length() > 0 ? View.VISIBLE : View.GONE);
        if (p != null && p.end > p.start) {
            bannerProgress.setProgress((int) Math.max(0, Math.min(1000, (now - p.start) * 1000 / (p.end - p.start))));
            bannerProgress.setVisibility(View.VISIBLE);
        } else bannerProgress.setVisibility(View.GONE);
    }

    private void onStatus(Engine.Status s) {
        if (s.serial != serial) return;
        Engine.Status before = lastStatus;
        lastStatus = s;
        lastSnr = s.snrValid ? s.snr : 0;
        if (monitoring || s.report != null || !s.locked) report = s.report;
        // Use the native byte counter's sample time. A slow UI update must
        // never look like a change in the RF transport rate.
        if (s.tsBps > 0) {
            bitrate = s.tsBps;
            lastBytes = 0;
        } else if (lastBytes == 0 || s.bytes < lastBytes || s.sampleNs <= rateStartNs) {
            lastBytes = s.bytes;
            rateStartNs = s.sampleNs;
            bitrate = 0;
        } else if (s.sampleNs - rateStartNs >= 2_000_000_000L) {
            bitrate = (s.bytes - lastBytes) * 8e9 / (s.sampleNs - rateStartNs);
            lastBytes = s.bytes;
            rateStartNs = s.sampleNs;
        }
        if (before == null || before.locked != s.locked || before.snrValid != s.snrValid || s.snrValid || s.sqValid) updateSignal();
        if (infoPanel.getVisibility() == View.VISIBLE) updateInfo();
    }

    private void updateSignal() {
        if (current != null && !current.playable() && !current.hasWatchTarget() && broadband == null) {
            bannerBars.setLevel(0);
            bannerSnr.setText("");
            return;
        }
        boolean locked = lastStatus == null || lastStatus.locked;
        int bars = locked ? Ui.bars(lastSnr) : 0;
        bannerBars.setLevel(bars);
        bannerSnr.setText(lastStatus != null && lastStatus.snrValid ? String.format(Locale.US, "%.1f dB", lastSnr)
                : !locked ? "No signal" : "");
        boolean sq = lastStatus != null && lastStatus.locked && lastStatus.sqValid;
        bannerSq.setVisibility(sq ? View.VISIBLE : View.GONE);
        if (sq) {
            bannerSq.setText(String.format(Locale.US, "Symbol quality %s%%", sqLabel(lastStatus.sq)));
            bannerSq.setTextColor(lastStatus.sq >= 99.9 ? Ui.TEXT_2 : lastStatus.sq >= 95 ? Ui.FAIR : Ui.POOR);
        }
    }

    // ------------------------------------------------------------ keys

    private static boolean volume(int code) {
        return code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN
                || code == KeyEvent.KEYCODE_VOLUME_MUTE;
    }

    // While a broadcast app has the remote, every key but Back, volume and channel goes to it.
    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        if (app != null && app.focused()) {
            int code = e.getKeyCode();
            if (volume(code)) return super.dispatchKeyEvent(e);
            boolean down = e.getAction() == KeyEvent.ACTION_DOWN;
            if (code == KeyEvent.KEYCODE_BACK) {
                if (!down) { hideApp(); showBanner(); }
                return true;
            }
            if (code == KeyEvent.KEYCODE_CHANNEL_UP || code == KeyEvent.KEYCODE_CHANNEL_DOWN) {
                if (down) { closeApp(); surf(code == KeyEvent.KEYCODE_CHANNEL_UP ? 1 : -1, e); }
                return true;
            }
            app.key(e);
            return true;
        }
        return super.dispatchKeyEvent(e);
    }

    /**
     * The remote, designed for arrows, OK and Back alone:
     *   watching   ↑ ↓ change channel · ← previous channel · OK or → Guide & more · Back hide / exit
     *   bar        ← → choose · OK open · ↑ ↓ change channel · Back close
     * Guide, Menu, Info, Red and number keys work too where the remote has them.
     */
    @Override public boolean onKeyDown(int code, KeyEvent event) {
        if (pendingWatch != null) return true;
        if (weakView.getVisibility() == View.VISIBLE) {
            if (volume(code)) return super.onKeyDown(code, event);
            if (!weakView.inDetail()) {
                switch (code) {
                    case KeyEvent.KEYCODE_DPAD_UP: case KeyEvent.KEYCODE_DPAD_DOWN: case KeyEvent.KEYCODE_DPAD_CENTER:
                    case KeyEvent.KEYCODE_ENTER: case KeyEvent.KEYCODE_NUMPAD_ENTER:
                        return super.onKeyDown(code, event);   // focus moves between rows; OK opens one
                    default: return true;
                }
            }
            switch (code) {
                case KeyEvent.KEYCODE_DPAD_UP: case KeyEvent.KEYCODE_DPAD_DOWN:
                    weakView.scrollBy(code == KeyEvent.KEYCODE_DPAD_DOWN ? 1 : -1);
                    return true;
                case KeyEvent.KEYCODE_DPAD_LEFT: case KeyEvent.KEYCODE_DPAD_RIGHT:
                case KeyEvent.KEYCODE_CHANNEL_UP: case KeyEvent.KEYCODE_CHANNEL_DOWN:
                    if (weak.size() > 1) weakOpen(weakIndex + (code == KeyEvent.KEYCODE_DPAD_RIGHT || code == KeyEvent.KEYCODE_CHANNEL_UP ? 1 : -1));
                    return true;
                case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER: case KeyEvent.KEYCODE_NUMPAD_ENTER:
                    weakRescan();
                    return true;
                default:
                    return true;   // Back on key up
            }
        }
        if (playback != null) {
            if (volume(code)) return super.onKeyDown(code, event);
            if (code == KeyEvent.KEYCODE_BACK) return true;   // on key up
            return playbackKey(code);
        }
        if (internetView.getVisibility() == View.VISIBLE) {
            if (volume(code)) return super.onKeyDown(code, event);
            internetView.key(code);
            return true;
        }
        if (scanScreen.getVisibility() == View.VISIBLE) {
            if (code == KeyEvent.KEYCODE_BACK) { scanCancel = true; scanHint.setText("Stopping…"); }
            return true;
        }
        if (recordingsView.getVisibility() == View.VISIBLE && dvrView.getVisibility() != View.VISIBLE) {
            if (volume(code)) return super.onKeyDown(code, event);
            switch (code) {
                case KeyEvent.KEYCODE_MENU: case KeyEvent.KEYCODE_SETTINGS:
                    closeRecordings(); openMenu(); return true;
                case KeyEvent.KEYCODE_DPAD_UP: case KeyEvent.KEYCODE_DPAD_DOWN: case KeyEvent.KEYCODE_DPAD_LEFT:
                case KeyEvent.KEYCODE_DPAD_RIGHT: case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER:
                case KeyEvent.KEYCODE_NUMPAD_ENTER:
                    return super.onKeyDown(code, event);   // focus moves between posters; OK clicks
                default:
                    return true;   // Back is handled on key up
            }
        }
        if (guideView.getVisibility() == View.VISIBLE) {
            if (guideView.key(code, event)) return true;
            if (code == KeyEvent.KEYCODE_MENU || code == KeyEvent.KEYCODE_SETTINGS) { closeGuide(); openMenu(); return true; }
            if (volume(code)) return super.onKeyDown(code, event);
            return true;
        }
        if (monitoring && !anyPanelOpen()) {
            switch (code) {
                case KeyEvent.KEYCODE_DPAD_LEFT: case KeyEvent.KEYCODE_DPAD_RIGHT:
                    infoPage = Math.floorMod(infoPage + (code == KeyEvent.KEYCODE_DPAD_RIGHT ? 1 : -1), infoPages());
                    infoOffset = 0;
                    updateInfo();
                    return true;
                case KeyEvent.KEYCODE_DPAD_UP: case KeyEvent.KEYCODE_DPAD_DOWN:
                    infoOffset = Math.max(0, infoOffset + (code == KeyEvent.KEYCODE_DPAD_DOWN ? 1 : -1));
                    updateInfo();
                    return true;
                case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER: case KeyEvent.KEYCODE_INFO:
                    toggleInfo();
                    return true;
                default:
                    break;
            }
        }
        int digit = digitFor(code);
        if (digit >= 0 || code == KeyEvent.KEYCODE_PERIOD || code == KeyEvent.KEYCODE_MINUS
                || code == KeyEvent.KEYCODE_NUMPAD_DOT) {
            enterDigit(digit >= 0 ? (char) ('0' + digit) : '.');
            return true;
        }
        boolean panel = anyPanelOpen();
        if (barOpen) bumpBar();
        switch (code) {
            case KeyEvent.KEYCODE_PROG_RED:
                onBroadcasterApp(current);
                return true;
            case KeyEvent.KEYCODE_CHANNEL_UP:
                surf(1, event);
                return true;
            case KeyEvent.KEYCODE_CHANNEL_DOWN:
                surf(-1, event);
                return true;
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_DPAD_DOWN:
                if (panel) break;           // Lists and Settings move their focus.
                surf(code == KeyEvent.KEYCODE_DPAD_UP ? 1 : -1, event);
                return true;
            case KeyEvent.KEYCODE_LAST_CHANNEL:
                lastChannel(event);
                return true;
            case KeyEvent.KEYCODE_DPAD_LEFT:
                if (panel || barOpen) break;  // The bar moves between its buttons.
                lastChannel(event);
                return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                if (panel || barOpen) break;
                if (tunerBusy) {
                    if (event.getRepeatCount() == 0) openStockSettings();
                    return true;
                }
                openBar(actionGuide);
                return true;
            case KeyEvent.KEYCODE_INFO:
                toggleInfo();
                return true;
            case KeyEvent.KEYCODE_CAPTIONS:
                if (event.getRepeatCount() == 0) toggleCaptions();
                return true;
            case KeyEvent.KEYCODE_MEDIA_AUDIO_TRACK:
                if (event.getRepeatCount() == 0) openAv();
                return true;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
                if (typed.length() > 0) { commitEntry(); return true; }
                if (!panel && !barOpen && current != null && current.hasWatchTarget()) {
                    // Held OK opens GTMedia (onKeyLongPress); a short press opens the bar on release.
                    if (event.getRepeatCount() == 0) event.startTracking();
                    return true;
                }
                if (message.getVisibility() == View.VISIBLE && engine == null) {
                    permissionAsked = false;
                    hideMessage();
                    openTuner();
                    return true;
                }
                if (!panel && !barOpen && appPrompt != null && appPrompt == current && app.channel() != current) {
                    if (event.getRepeatCount() == 0) { Channel c = appPrompt; appPrompt = null; onBroadcasterApp(c); }
                    return true;
                }
                if (panel || barOpen) break;
                if (event.getRepeatCount() == 0) openBar(app.running() && app.channel() == current ? actionApp : actionGuide);
                return true;
            case KeyEvent.KEYCODE_PROG_GREEN:   // Green: watch a protected channel in GTMedia
                if (event.getRepeatCount() == 0 && current != null && current.hasWatchTarget()) {
                    closePanels();
                    closeBar();
                    handoff(current);
                }
                return true;
            case KeyEvent.KEYCODE_GUIDE:
            case KeyEvent.KEYCODE_PROG_BLUE:
                openGuide();
                return true;
            case KeyEvent.KEYCODE_TV:
                openList();
                return true;
            case KeyEvent.KEYCODE_MENU:
            case KeyEvent.KEYCODE_SETTINGS:
                if (menuPanel.getVisibility() == View.VISIBLE) closePanels();
                else openMenu();
                return true;
            case KeyEvent.KEYCODE_BACK:
                return true;   // Handled on key up.
            default:
                break;
        }
        return super.onKeyDown(code, event);
    }

    @Override public boolean onKeyLongPress(int code, KeyEvent event) {
        if ((code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_NUMPAD_ENTER)
                && !anyPanelOpen() && !barOpen && current != null && current.hasWatchTarget() && pendingWatch == null) {
            handoff(current);
            return true;
        }
        return super.onKeyLongPress(code, event);
    }

    @Override public boolean onKeyUp(int code, KeyEvent event) {
        if ((code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_NUMPAD_ENTER)
                && event.isTracking()) {
            // A short OK on a protected channel: the bar, as on any channel. A held one went to GTMedia.
            if (!event.isCanceled() && pendingWatch == null && !anyPanelOpen() && !barOpen && current != null)
                openBar(app.running() && app.channel() == current ? actionApp : actionGuide);
            return true;
        }
        if (weakView.getVisibility() == View.VISIBLE) {
            if (code == KeyEvent.KEYCODE_BACK) {
                if (weakView.inDetail()) weakList(weakIndex);
                else { closeWeak(true); openMenu(); }
                return true;
            }
            if (volume(code)) return super.onKeyUp(code, event);
            return true;
        }
        if (playback != null) {
            if (code == KeyEvent.KEYCODE_BACK) { stopPlayback(true); return true; }
            if (volume(code)) return super.onKeyUp(code, event);
            return true;
        }
        if (internetView.getVisibility() == View.VISIBLE) {
            if (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_MENU) internetView.close();
            return true;
        }
        if (pendingWatch != null) return true;
        if (code == KeyEvent.KEYCODE_BACK) {
            if (monitoring && !anyPanelOpen()) { toggleInfo(); return true; }
            if (scanScreen.getVisibility() == View.VISIBLE) return true;
            if (guideView.getVisibility() == View.VISIBLE) { onGuideClose(); return true; }
            if (typed.length() > 0) { clearEntry(); return true; }
            if (dvrView.getVisibility() == View.VISIBLE && dvrView.back()) return true;
            if (dvrView.getVisibility() == View.VISIBLE && recordingsView.getVisibility() == View.VISIBLE) {
                fade(dvrView, false);   // Scheduled / Storage over the gallery: back to the posters
                recordingsView.cover(false);
                recordingsView.refresh();
                return true;
            }
            if (recordingsView.getVisibility() == View.VISIBLE) {
                if (!recordingsView.back()) closeRecordings();
                return true;
            }
            if (anyPanelOpen()) {
                closePanels();
                if (tunerBusy) ui.postDelayed(this::showBusyHelp, 200);
                return true;
            }
            if (barOpen) { closeBar(); fade(banner, false); return true; }
            if (banner.getVisibility() == View.VISIBLE && banner.getAlpha() > 0) { fade(banner, false); return true; }
            if (app.shown()) { closeApp(); return true; }   // Clears an app's overlay from the picture.
            long now = SystemClock.uptimeMillis();
            if (now - backPressedUptime < 2500) { finish(); return true; }
            backPressedUptime = now;
            showMessage(null, "Press Back again to exit", false);
            ui.postDelayed(() -> { if ("Press Back again to exit".contentEquals(messageDetail.getText())) hideMessage(); }, 2500);
            return true;
        }
        if ((code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN
                || code == KeyEvent.KEYCODE_CHANNEL_UP || code == KeyEvent.KEYCODE_CHANNEL_DOWN)
                && !anyPanelOpen() && ui.hasCallbacks(tuneDeferred)) {
            tuneDeferred.run();   // Released after holding: tune where the banner stopped.
            return true;
        }
        return super.onKeyUp(code, event);
    }

    // ------------------------------------------------------------ audio tracks and captions
    //
    // ATSC 1.0: the PMT lists the audio tracks (language, described video...) and the caption
    // services; the engine switches the audio PID. Captions (CEA-608/708) come out of the video
    // (Player.onCaptions) and Captions.java draws them. ATSC 3.0: the S-TSID and MPD list the audio
    // routes and IMSC1 caption routes; the engine switches the audio route and delivers the chosen
    // caption route's documents (Player.onCaptionDocument), drawn by the time of the shown picture.
    // The choices follow the viewer from channel to channel by language; captions default to the
    // device's own Captions setting.

    private Captions captions;
    private LinearLayout avPanel, avItems;
    private final List<Engine.AudioTrack> audioTracks = new ArrayList<>();
    private final List<Engine.CaptionService> captionServices = new ArrayList<>();
    private int audioChosenSerial = -1, ccChosenSerial = -1;

    @Override public void onCaptions(int s, byte[] cc) {
        ui.post(() -> { if (s == serial && captions != null) captions.feed(cc); });
    }

    @Override public void onCaptionDocument(int s, long pts, byte[] ttml) {
        if (s != serial) return;
        Captions.Imsc.Doc d = Captions.Imsc.parse(ttml, pts);   // off the UI thread
        if (d == null) { Log.w(TAG, "captions: an IMSC1 document could not be read (" + ttml.length + " bytes)"); return; }
        ui.post(() -> { if (s == serial && captions != null) captions.feedImsc(d); });
    }

    /** Selects captions and, for ATSC 3.0 IMSC1, has the engine deliver that route. */
    private void selectCaptions(Captions.Choice c) {
        captions.select(c);
        int route = c != null && c.imsc ? c.number : 0;
        if (engine != null) engine.captionRoute(route);
        if (player != null) player.readCaptions(route != 0);
        ui.removeCallbacks(imscTick);
        if (route != 0) ui.post(imscTick);
    }

    // The IMSC1 clock: the time of the picture on screen, ten times a second.
    private final Runnable imscTick = new Runnable() {
        @Override public void run() {
            if (captions == null || captions.choice() == null || !captions.choice().imsc) return;
            captions.imscTime(player != null ? player.shownPts(serial) : Long.MIN_VALUE);
            ui.postDelayed(this, 100);
        }
    };

    private android.view.accessibility.CaptioningManager captioning() {
        return (android.view.accessibility.CaptioningManager) getSystemService(Context.CAPTIONING_SERVICE);
    }

    private boolean ccOn() {
        android.view.accessibility.CaptioningManager cm = captioning();
        return prefs.getBoolean("cc_on", cm != null && cm.isEnabled());
    }

    private String ccLang() {
        String l = prefs.getString("cc_lang", null);
        if (l != null) return l;
        android.view.accessibility.CaptioningManager cm = captioning();
        Locale loc = cm != null && cm.getLocale() != null ? cm.getLocale() : Locale.getDefault();
        try { return loc.getISO3Language(); } catch (java.util.MissingResourceException e) { return "eng"; }
    }

    private void newChannelTracks() {
        audioTracks.clear();
        captionServices.clear();
        audioChosenSerial = ccChosenSerial = -1;
        if (captions != null) {
            captions.reset();
            selectCaptions(ccOn() ? new Captions.Choice(true, 1) : null);   // refined once the PMT / S-TSID is in
        }
    }

    private void refreshTracks() {
        audioTracks.clear();
        captionServices.clear();
        if (engine == null || current == null) return;
        engine.tracks(audioTracks, captionServices);
    }

    private void applyTrackChoices() {
        refreshTracks();
        autoAudio();
        autoCaptions();
        updateBannerChips();
        if (avPanel != null && avPanel.getVisibility() == View.VISIBLE) fillAv(false);
    }

    private void onCaptionServicesSeen() {
        autoCaptions();
        updateBannerChips();
        if (avPanel != null && avPanel.getVisibility() == View.VISIBLE) fillAv(false);
    }

    private boolean hasCaptions() {
        return !captionServices.isEmpty() || (captions != null && !captions.seen().isEmpty());
    }

    /** The viewer's language (and described video) from an earlier choice, on this channel's tracks. */
    private void autoAudio() {
        if (audioChosenSerial == serial || audioTracks.size() < 2) return;
        String lang = prefs.getString("audio_lang", "");
        boolean described = prefs.getBoolean("audio_described", false);
        if (lang.isEmpty() && !described) return;
        Engine.AudioTrack best = null, playing = null;
        int bestScore = -1;
        for (Engine.AudioTrack t : audioTracks) {
            int score = (!lang.isEmpty() && lang.equals(t.lang) ? 2 : 0) + ((t.kind == 3) == described ? 1 : 0);
            if (score > bestScore) { bestScore = score; best = t; }
            if (t.playing) playing = t;
        }
        if (best != null && best != playing && best.pid != (playing != null ? playing.pid : -1)) {
            Log.i(TAG, "audio: " + trackLabel(best) + " (as chosen before)");
            engine.selectAudio(best.pid);
        }
        audioChosenSerial = serial;
    }

    /** Captions on: the viewer's language first, 708 before 608, else what the channel carries. */
    private void autoCaptions() {
        if (captions == null || ccChosenSerial == serial) return;
        selectCaptions(ccOn() ? bestCaption() : null);
    }

    private Captions.Choice bestCaption() {
        String lang = ccLang();
        // ATSC 3.0's own captions (IMSC1) first, then 708 before 608; the viewer's language first.
        for (Engine.CaptionService c : captionServices) if (c.imsc && lang.equals(c.lang)) return choiceOf(c);
        for (Engine.CaptionService c : captionServices) if (c.digital && lang.equals(c.lang)) return choiceOf(c);
        for (Engine.CaptionService c : captionServices) if (!c.digital && lang.equals(c.lang)) return choiceOf(c);
        for (Engine.CaptionService c : captionServices) if (c.imsc) return choiceOf(c);
        for (Engine.CaptionService c : captionServices) if (c.digital) return choiceOf(c);
        for (Engine.CaptionService c : captionServices) return choiceOf(c);
        List<Captions.Choice> seen = captions.seen();
        for (Captions.Choice c : seen) if (c.digital && c.number == 1) return c;
        for (Captions.Choice c : seen) if (!c.digital && c.number == 1) return c;
        return seen.isEmpty() ? new Captions.Choice(true, 1) : seen.get(0);
    }

    private static Captions.Choice choiceOf(Engine.CaptionService c) {
        if (c.imsc) return Captions.Choice.imsc(c.number);
        return c.digital ? new Captions.Choice(true, c.number) : new Captions.Choice(false, c.number == 2 ? 3 : 1);
    }

    private static String language(String iso) {
        if (iso == null || iso.isEmpty()) return "";
        String name = new Locale(iso).getDisplayLanguage();
        return name == null || name.isEmpty() || name.equalsIgnoreCase(iso) ? iso.toUpperCase(Locale.US) : name;
    }

    private static final String[] KINDS = {"", "Music & effects", "Hearing impaired", "Described video", "Dialogue",
            "Commentary", "Emergency", "Voice over", "Clean effects"};
    private static final String[] LAYOUTS = {"", "Mono", "Stereo", "Dual mono", "Surround"};

    private String trackLabel(Engine.AudioTrack t) {
        List<String> parts = new ArrayList<>();
        String lang = language(t.lang);
        parts.add(lang.isEmpty() ? "Track " + (audioTracks.indexOf(t) + 1) : lang);
        if (t.kind > 0 && t.kind < KINDS.length) parts.add(KINDS[t.kind]);
        // The playing track: what the stream itself says (HE-AAC, MP2...); the others as signalled.
        String codec = t.playing && audioCodecSerial == serial && !audioCodecNow.isEmpty() ? audioCodecNow : Channel.codecLabel(t.codec);
        if (!codec.isEmpty()) parts.add(codec);
        if (t.layout > 0 && t.layout < LAYOUTS.length) parts.add(LAYOUTS[t.layout]);
        return android.text.TextUtils.join("  ·  ", parts);
    }

    private String captionLabel(Captions.Choice c) {
        Engine.CaptionService announced = null;
        for (Engine.CaptionService s : captionServices) if (choiceOf(s).same(c)) announced = s;
        String what = c.imsc ? "Broadcast captions" : c.digital ? "Service " + c.number : "CC" + c.number;
        if (announced == null) return what;
        String lang = language(announced.lang);
        return (lang.isEmpty() ? "" : lang + "  ·  ") + what + (announced.easyReader ? "  ·  Easy reader" : "");
    }

    private List<Captions.Choice> captionChoices() {
        List<Captions.Choice> out = new ArrayList<>();
        for (Engine.CaptionService s : captionServices) {
            Captions.Choice c = choiceOf(s);
            boolean dup = false;
            for (Captions.Choice o : out) dup |= o.same(c);
            if (!dup) out.add(c);
        }
        for (Captions.Choice c : captions.seen()) {
            boolean dup = false;
            for (Captions.Choice o : out) dup |= o.same(c);
            if (!dup) out.add(c);
        }
        return out;
    }

    private void toggleCaptions() {
        if (current == null || captions == null) return;
        boolean on = captions.choice() == null;
        prefs.edit().putBoolean("cc_on", on).apply();
        ccChosenSerial = -1;
        refreshTracks();
        autoCaptions();
        Captions.Choice c = captions.choice();
        Toast.makeText(this, c == null ? "Captions off" : "Captions on  ·  " + captionLabel(c), Toast.LENGTH_SHORT).show();
        if (avPanel.getVisibility() == View.VISIBLE) fillAv(false);
    }

    private void openAv() {
        if (current == null) return;
        if (monitoring) toggleInfo();
        closeBar();
        fade(banner, false);
        fade(listPanel, false);
        fade(menuPanel, false);
        hideMessage();
        refreshTracks();
        fillAv(true);
        fade(avPanel, true);
    }

    private void fillAv(boolean focus) {
        View had = getCurrentFocus();
        Object hadTag = had != null && had.getParent() == avItems ? had.getTag() : null;
        avItems.removeAllViews();
        View focusRow = null;
        addAvHeader("Audio");
        if (audioTracks.isEmpty()) {
            addAvRow(current.standard == 3 ? "As broadcast  ·  " + audioLabelNow() : current.atype == 0 ? "None" : audioLabelNow(),
                    true, null, "a");
        } else {
            for (Engine.AudioTrack t : audioTracks) {
                View row = addAvRow(trackLabel(t), t.playing, () -> chooseAudio(t), "a" + t.pid);
                if (t.playing && focusRow == null) focusRow = row;
            }
        }
        addAvHeader("Captions");
        Captions.Choice now = captions.choice();
        View off = addAvRow("Off", now == null, () -> chooseCaptions(null), "c-");
        List<Captions.Choice> choices = captionChoices();
        for (Captions.Choice c : choices) addAvRow(captionLabel(c), c.same(now), () -> chooseCaptions(c), "c" + c.key());
        if (now != null && choices.isEmpty())
            addAvRow("On  ·  waiting for caption data", true, () -> chooseCaptions(now), "c" + now.key());
        if (focusRow == null) focusRow = avItems.getChildCount() > 1 ? avItems.getChildAt(1) : off;
        View target = null;
        if (hadTag != null) for (int i = 0; i < avItems.getChildCount(); i++) if (hadTag.equals(avItems.getChildAt(i).getTag())) target = avItems.getChildAt(i);
        if (target == null && focus) target = focusRow;
        if (target != null) target.requestFocus();
    }

    private void addAvHeader(String label) {
        TextView h = Ui.text(this, 15, Ui.TEXT_3, Ui.MEDIUM);
        h.setText(label.toUpperCase(Locale.US));
        h.setPadding(Ui.dp(this, 18), Ui.dp(this, avItems.getChildCount() == 0 ? 4 : 18), 0, Ui.dp(this, 6));
        avItems.addView(h);
    }

    private View addAvRow(String label, boolean checked, Runnable action, String tag) {
        TextView b = Ui.text(this, 19, Ui.TEXT, Ui.MEDIUM);
        b.setText((checked ? "✓   " : "      ") + label);
        b.setTextColor(Ui.onFocus(Ui.TEXT));
        b.setSingleLine(true);
        b.setEllipsize(android.text.TextUtils.TruncateAt.END);
        b.setTag(tag);
        b.setFocusable(true);
        b.setBackground(Ui.focusable(this, 14));
        b.setPadding(Ui.dp(this, 18), Ui.dp(this, 13), Ui.dp(this, 18), Ui.dp(this, 13));
        if (action != null) b.setOnClickListener(v -> action.run());
        avItems.addView(b, Ui.margins(this, 0, 0, 0, 4));
        return b;
    }

    private void chooseAudio(Engine.AudioTrack t) {
        if (engine == null) return;
        engine.selectAudio(t.pid);
        audioChosenSerial = serial;
        prefs.edit().putString("audio_lang", t.lang).putBoolean("audio_described", t.kind == 3).apply();
        Log.i(TAG, "audio: " + trackLabel(t) + " (viewer's choice)");
        ui.postDelayed(() -> { if (avPanel.getVisibility() == View.VISIBLE) { refreshTracks(); fillAv(false); } }, 150);
    }

    private void chooseCaptions(Captions.Choice c) {
        selectCaptions(c);
        ccChosenSerial = serial;
        SharedPreferences.Editor e = prefs.edit().putBoolean("cc_on", c != null);
        if (c != null) for (Engine.CaptionService s : captionServices) if (choiceOf(s).same(c) && !s.lang.isEmpty()) e.putString("cc_lang", s.lang);
        e.apply();
        Log.i(TAG, "captions: " + (c == null ? "off" : captionLabel(c)) + " (viewer's choice)");
        fillAv(false);
        updateBannerChips();
    }

    private void buildAv(Context c) {
        avPanel = Ui.column(c);
        avPanel.setBackground(Ui.panel(c));
        avPanel.setPadding(Ui.dp(c, 12), Ui.dp(c, 30), Ui.dp(c, 12), Ui.dp(c, 22));
        TextView title = Ui.text(c, 26, Ui.TEXT, Ui.BOLD);
        title.setText("Audio & Captions");
        title.setPadding(Ui.dp(c, 18), 0, 0, Ui.dp(c, 14));
        avPanel.addView(title);
        android.widget.ScrollView scroll = new android.widget.ScrollView(c);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setClipToPadding(false);
        scroll.setPadding(Ui.dp(c, 10), Ui.dp(c, 6), Ui.dp(c, 10), Ui.dp(c, 6));
        avItems = Ui.column(c);
        scroll.addView(avItems);
        avPanel.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        TextView hint = Ui.text(c, 14, Ui.TEXT_3, Ui.REGULAR);
        hint.setText("OK  Choose    ·    Back  Close    ·    Caption style: device Settings › Accessibility › Captions");
        hint.setPadding(Ui.dp(c, 18), Ui.dp(c, 14), Ui.dp(c, 10), 0);
        avPanel.addView(hint);
        FrameLayout.LayoutParams p = frame(Ui.dp(c, 560), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END | Gravity.CENTER_VERTICAL);
        p.setMargins(0, Ui.dp(c, 36), Ui.dp(c, 54), Ui.dp(c, 36));
        avPanel.setVisibility(View.GONE);
        root.addView(avPanel, p);
    }


    // ------------------------------------------------------------ bar

    /** Shows the banner with its action row and focuses one button. */
    private void openBar(View focus) {
        if (current == null) { openMenu(); return; }
        hideMessage();
        barOpen = true;
        updateActions();
        actions.setVisibility(View.VISIBLE);
        bannerHint.setVisibility(View.GONE);
        showBanner();
        View target = focus != null && focus.getVisibility() == View.VISIBLE ? focus : actionGuide;
        target.requestFocus();
        bumpBar();
    }

    private void closeBar() {
        if (!barOpen) return;
        barOpen = false;
        View f = getCurrentFocus();
        if (f != null && f.getParent() == actions) f.clearFocus();
        actions.setVisibility(View.GONE);
        bannerHint.setVisibility(View.VISIBLE);
    }

    private void bumpBar() {
        if (!barOpen) return;
        ui.removeCallbacks(hideBanner);
        ui.postDelayed(hideBanner, BAR_MS);
    }

    private void updateActions() {
        if (actionApp == null) return;
        boolean available = current != null && appEntry(current) != null;
        actionApp.setVisibility(available ? View.VISIBLE : View.GONE);
        actionApp.setText(app.running() && app.channel() == current ? "Broadcast App  ·  open" : "Broadcast App");
        actionWatch.setVisibility(current != null && current.hasWatchTarget() && stockAvailable ? View.VISIBLE : View.GONE);
        Dvr.Session rec = dvr.current();
        actionRecord.setText(rec != null ? "■  Stop recording" : "●  Record");
        actionRecord.setVisibility(rec != null || recordable(current) ? View.VISIBLE : View.GONE);
    }

    private static boolean recordable(Channel c) {
        return c != null && !c.internetOnly() && !c.isProtected && c.playable();
    }

    /** False for channels on another RF while a recording holds the one tuner. */
    @Override public boolean reachable(Channel c) {
        Dvr.Session s = dvr.current();
        return s == null || Engine.sameMultiplex(s.channel, c);
    }

    // ------------------------------------------------------------------ DVR

    private void toggleRecord() {
        closeBar();
        fade(banner, false);
        if (dvr.recording()) {
            Dvr.Session s = dvr.current();
            dvr.stop("Stopped");
            Toast.makeText(this, "Saved \"" + s.title + "\" to " + dvr.location().label, Toast.LENGTH_LONG).show();
            return;
        }
        Engine e;
        synchronized (engineLock) { e = engine; }
        if (e == null || !recordable(current)) {
            Toast.makeText(this, "This channel can't be recorded.", Toast.LENGTH_SHORT).show();
            return;
        }
        long now = System.currentTimeMillis() / 1000;
        Guide.Program p = guide.now(current.numberLabel(), current.standard == 3, now);
        String title = p != null && !p.title.isEmpty() ? p.title : (current.name.isEmpty() ? "Channel " + current.numberLabel() : current.name);
        long until = p != null && p.end > now ? p.end + Dvr.PAD_AFTER : now + 3600;
        String error = dvr.start(e, current, title, p == null ? "" : p.description, p == null ? "" : p.image,
                p == null ? now : p.start, until, p == null ? "" : p.id, p == null ? "" : p.genre, p == null ? "" : p.rating);
        Toast.makeText(this, error != null ? error : "Recording \"" + title + "\" until "
                + clockFormat.format(new Date(until * 1000)) + "  ·  Recordings to stop", Toast.LENGTH_LONG).show();
    }

    private void openRecordings() {
        closePanels();
        fade(banner, false);
        hideMessage();
        recordingsView.open(dvr);
        recordingsView.animate().cancel();
        recordingsView.setAlpha(1f);
        recordingsView.setVisibility(View.VISIBLE);   // No fade: the corner must line up with the picture.
        recordingsInset = true;
        fitVideo();
    }

    private void closeRecordings() {
        recordingsInset = false;
        recordingsView.cover(false);
        recordingsView.setVisibility(View.GONE);
        fitVideo();
    }

    @Override public void onRecordingsScheduled() {
        recordingsView.cover(true);
        dvrView.showScheduled(dvr);
        fade(dvrView, true);
    }

    @Override public void onDvrChanged() {
        ui.post(() -> {
            updateActions();
            if (guideView.getVisibility() == View.VISIBLE) guideView.invalidate();
            if (listPanel.getVisibility() == View.VISIBLE) adapter.notifyDataSetChanged();
            if (recordingsView.getVisibility() == View.VISIBLE && dvrView.getVisibility() != View.VISIBLE) recordingsView.refresh();
        });
    }

    @Override public boolean onDvrTune(Channel c) {
        if (engine == null || scanning) return false;
        if (playback != null) {   // a scheduled recording needs the tuner: live TV comes back
            Toast.makeText(this, "Recording \"" + c.name + "\" now; playback stopped.", Toast.LENGTH_LONG).show();
            stopPlayback(false);
        }
        if (c != current) {
            closePanels();
            tune(c, SystemClock.uptimeMillis());
        }
        return true;
    }

    @Override public void onDvrPlay(Dvr.Recording r) {
        fade(dvrView, false);
        playbackFrom = r;
        playRecording(r);
    }

    /** Live TV gives the screen to a recording; Back returns to the channel that was on. */
    private void playRecording(Dvr.Recording r) {
        if (surface == null) return;
        stopPlayback(false);
        closePanels();
        fade(banner, false);
        hideMessage();
        clearEntry();
        cancelTuneCallbacks();
        stopBroadband();
        if (app.channel() != null) { app.stop(null); appScale = appScaleWanted = null; }
        if (player != null) { player.release(); player = null; }
        Engine e;
        synchronized (engineLock) { e = engine; }
        if (e != null && !dvr.recording()) e.stop();   // a recording in progress keeps the tuner
        serial = -1;
        firstFrame = true;                              // nothing live to wait for
        scrim.animate().cancel();
        scrim.setAlpha(0f);
        displayAspect = 0;
        fitVideo();
        playback = new RecordingPlayer(r, surface.getSurface(), ui, new RecordingPlayer.Listener() {
            @Override public void onPlaybackEnded() {
                Toast.makeText(MainActivity.this, "End of \"" + r.title() + "\"", Toast.LENGTH_SHORT).show();
                stopPlayback(true);
            }
            @Override public void onPlaybackError(String message) {
                Toast.makeText(MainActivity.this, "Can't play \"" + r.title() + "\": " + message, Toast.LENGTH_LONG).show();
                stopPlayback(true);
            }
        });
        Log.i(TAG, "playing " + r.file.getName());
        playback.start();
        showPlaybackBar();
    }

    private void stopPlayback(boolean resumeLive) {
        RecordingPlayer p = playback;
        if (p == null) return;
        playback = null;
        ui.removeCallbacks(playbackTick);
        fade(playbackBar, false);
        p.release();   // frees the decoders before live TV takes the surface back
        Dvr.Recording from = playbackFrom;
        playbackFrom = null;
        if (resumeLive && current != null && started) requestTune(current, SystemClock.uptimeMillis());
        if (resumeLive && from != null) {   // back to the gallery, on the recording that played; live TV in the corner
            openRecordings();
            recordingsView.focusOn(from);
            recordingsView.refresh();
        }
    }

    private long playbackBarUntil;
    private final Runnable playbackTick = new Runnable() {
        @Override public void run() {
            RecordingPlayer p = playback;
            if (p == null) return;
            if (!p.paused() && SystemClock.uptimeMillis() > playbackBarUntil) { fade(playbackBar, false); return; }
            playbackBar.show(p);
            ui.postDelayed(this, 500);
        }
    };

    private void showPlaybackBar() {
        if (playback == null) return;
        playbackBarUntil = SystemClock.uptimeMillis() + 4000;
        playbackBar.show(playback);
        fade(playbackBar, true);
        ui.removeCallbacks(playbackTick);
        ui.postDelayed(playbackTick, 500);
    }

    /** The remote while a recording plays. */
    private boolean playbackKey(int code) {
        RecordingPlayer p = playback;
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER: case KeyEvent.KEYCODE_NUMPAD_ENTER:
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE: case KeyEvent.KEYCODE_SPACE:
                p.togglePause(); break;
            case KeyEvent.KEYCODE_DPAD_LEFT: case KeyEvent.KEYCODE_MEDIA_REWIND:
                p.seekBy(-10_000_000L); break;
            case KeyEvent.KEYCODE_DPAD_RIGHT: case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
                p.seekBy(30_000_000L); break;
            default: break;
        }
        showPlaybackBar();
        return true;
    }

    @Override public void onDvrDelete(Dvr.Recording r) { dvr.delete(r); }

    @Override public void onDvrCancel(Dvr.Scheduled s) {
        dvr.cancel(s);
        dvrView.showScheduled(dvr);
    }

    @Override public void onDvrStop() {
        dvr.stop("Stopped");
        if (recordingsView.getVisibility() == View.VISIBLE) recordingsView.open(dvr);
    }

    @Override public void onDvrLocation(String id) { dvr.setLocation(id); updateSettings(); }

    @Override public void onDvrStorage() {
        recordingsView.cover(true);
        dvrView.showStorage(dvr);
        fade(dvrView, true);
    }

    @Override public boolean onGuideRecord(Channel c, Guide.Program p) {
        if (c.isProtected && dvr.scheduled(c, p) == null) {
            Toast.makeText(this, "Protected channels can't be recorded.", Toast.LENGTH_SHORT).show();
            return false;
        }
        boolean on = dvr.toggle(c, p);
        Dvr.Scheduled s = dvr.scheduled(c, p);
        String clash = "";
        if (s != null) for (Dvr.Scheduled o : dvr.conflicts(s, channels)) clash = "  ·  Overlaps \"" + o.title + "\" on another RF";
        Toast.makeText(this, on ? "Will record \"" + p.title + "\"" + clash : "Recording of \"" + p.title + "\" cancelled",
                Toast.LENGTH_SHORT).show();
        return on;
    }

    @Override public int recordState(Channel c, Guide.Program p) {
        Dvr.Session s = dvr.current();
        long now = System.currentTimeMillis() / 1000;
        if (s != null && s.channel == c && p.start <= now && p.end > now) return 2;
        return dvr.scheduled(c, p) != null ? 1 : 0;
    }

    private static int digitFor(int code) {
        if (code >= KeyEvent.KEYCODE_0 && code <= KeyEvent.KEYCODE_9) return code - KeyEvent.KEYCODE_0;
        if (code >= KeyEvent.KEYCODE_NUMPAD_0 && code <= KeyEvent.KEYCODE_NUMPAD_9) return code - KeyEvent.KEYCODE_NUMPAD_0;
        return -1;
    }

    private void lastChannel(KeyEvent event) {
        if (previous != null && channels.contains(previous)) requestTune(previous, event.getEventTime());
        else showBanner();
    }

    // ------------------------------------------------------------ number entry

    private void enterDigit(char ch) {
        if (ch == '.' && (typed.length() == 0 || typed.indexOf(".") >= 0)) return;
        if (typed.length() >= 6) return;
        typed.append(ch);
        entry.setText(typed);
        fade(entry, true);
        ui.removeCallbacks(commitEntry);
        List<Channel> m = matches(typed.toString());
        boolean exact = false;
        for (Channel c : m) if (label(c, typed).equals(typed.toString())) exact = true;
        ui.postDelayed(commitEntry, exact && m.size() == 1 ? 350 : m.isEmpty() ? 900 : ENTRY_MS);
    }

    private static String label(Channel c, CharSequence typed) {
        return typed.toString().indexOf('.') >= 0 ? c.numberLabel() : c.digits();
    }

    private List<Channel> matches(String t) {
        List<Channel> out = new ArrayList<>();
        for (Channel c : channels) if (label(c, t).startsWith(t)) out.add(c);
        return out;
    }

    private void commitEntry() {
        ui.removeCallbacks(commitEntry);
        String t = typed.toString();
        if (t.isEmpty()) return;
        Channel pick = null;
        for (Channel c : channels) if (label(c, t).equals(t) && (pick == null || c.playable() && !pick.playable())) pick = c;
        if (pick == null && t.indexOf('.') < 0) {
            try {
                int major = Integer.parseInt(t);
                for (Channel c : channels) if (c.major == major && (pick == null || c.playable() && !pick.playable())) pick = c;
            } catch (NumberFormatException ignored) {
            }
        }
        if (pick == null) {
            List<Channel> m = matches(t);
            if (!m.isEmpty()) pick = m.get(0);
        }
        if (pick == null) {
            entry.setText("No channel " + t);
            typed.setLength(0);
            ui.postDelayed(() -> { if (typed.length() == 0) fade(entry, false); }, 1200);
            return;
        }
        clearEntry();
        requestTune(pick, SystemClock.uptimeMillis());
    }

    private void clearEntry() {
        ui.removeCallbacks(commitEntry);
        typed.setLength(0);
        fade(entry, false);
    }

    // ------------------------------------------------------------ scan

    private static final int[] RF_ORDER = buildRfOrder();

    private static int[] buildRfOrder() {
        int[] out = new int[35];
        int i = 0;
        for (int rf = 14; rf <= 36; rf++) out[i++] = rf;   // UHF first: most stations live there.
        for (int rf = 7; rf <= 13; rf++) out[i++] = rf;
        for (int rf = 2; rf <= 6; rf++) out[i++] = rf;
        return out;
    }

    /**
     * Visits every multiplex in the channel list with no picture or sound, long enough to
     * collect its guide: PSIP EIT/ETT on ATSC 1.0 (~6 s), the ESG carousel on ATSC 3.0 (~14 s).
     */
    private void startGuideUpdate() {
        if (engine == null || scanning || channels.isEmpty()) return;
        stopBroadband();
        List<Channel> muxes = new ArrayList<>();
        for (Channel c : channels) {
            boolean seen = false;
            for (Channel m : muxes) seen |= m.rf == c.rf && m.standard == c.standard;
            if (!seen && (c.standard == 1 || c.playable() || c.internetOnly() || c.isProtected)) muxes.add(c);
        }
        closePanels();
        hideMessage();
        fade(banner, false);
        scanning = true;
        scanCancel = false;
        serial = -1;
        engine.stop();
        scrim.setAlpha(1f);
        scanFound.removeAllViews();
        scanTitle.setText("Updating the guide");
        scanDetail.setText("Reading program listings from every station");
        scanCount.setText("");
        scanHint.setText("Press Back to stop");
        scanProgress.setMax(muxes.size());
        scanProgress.setProgress(0);
        scanScreen.setAlpha(1f);
        scanScreen.setVisibility(View.VISIBLE);
        Engine e = engine;
        long t0 = SystemClock.uptimeMillis();
        worker.execute(() -> {
            int done = 0;
            for (Channel m : muxes) {
                if (scanCancel) break;
                int step = done;
                StringBuilder names = new StringBuilder();
                for (Channel c : channels)
                    if (c.rf == m.rf && c.standard == m.standard) names.append(names.length() > 0 ? "   " : "").append(c.numberLabel());
                ui.post(() -> {
                    scanProgress.setProgress(step);
                    scanDetail.setText(String.format(Locale.US, "RF %d  ·  %s  ·  %s", m.rf, m.standardLabel(), names));
                });
                tunedRf = m.rf;
                e.harvest(m);
                long until = SystemClock.uptimeMillis() + (m.standard == 3 ? 14_000 : 6_000);
                while (!scanCancel && SystemClock.uptimeMillis() < until) SystemClock.sleep(100);
                done++;
            }
            Log.i(TAG, "guide update " + done + " multiplexes in " + (SystemClock.uptimeMillis() - t0) + " ms");
            ui.post(() -> {
                scanning = false;
                fade(scanScreen, false);
                scrim.setAlpha(0f);
                if (!started || engine == null) return;
                Channel resume = current != null ? find(current.key()) : null;
                tune(resume != null && resume.playable() ? resume : firstPlayable(), SystemClock.uptimeMillis());
                openGuide();
            });
        });
    }

    private void startScan() { scan(RF_ORDER, false); }

    // ------------------------------------------------------------------ Manual tune ----
    // One RF channel, chosen with Left/Right in Settings and scanned with OK. Additive: channels on
    // every other RF stay as they are; this RF's entries are replaced only when it finds channels;
    // a weak ATSC 3.0 broadcast joins Weak broadcasts. Then it plays the first channel found.
    private int manualScanRf;

    private int manualRf() {
        int rf = prefs.getInt("manual_rf", current != null ? current.rf : 14);
        return rf < 2 || rf > Channel.MAX_RF ? 14 : rf;
    }

    private String manualSummary() {
        int rf = manualRf(), saved = 0;
        for (Channel ch : channels) if (ch.rf == rf) saved++;
        boolean isWeak = false;
        for (WeakBroadcast w : weak) if (w.rf == rf) isWeak = true;
        String band = rf <= 6 ? "Lo-VHF" : rf <= 13 ? "Hi-VHF" : rf <= 36 ? "UHF" : "UHF  ·  outside the US TV band since the repack";
        return String.format(Locale.US, "‹  RF %d  ›   %d MHz  ·  %s", rf, Channel.hzFor(rf) / 1000000, band)
                + (saved > 0 ? "  ·  " + saved + (saved == 1 ? " channel saved" : " channels saved")
                   : isWeak ? "  ·  weak ATSC 3.0 broadcast" : "")
                + "\n← → Choose RF channel   ·   OK Scan it and add what it finds";
    }

    private void manualTune(int rf) {
        if (engine == null || scanning) return;
        manualScanRf = rf;
        weakAfterRecheck = false;
        scan(new int[]{rf}, true);
    }

    /** Scans only the RFs where the last scan saw a broadcast too weak to list. */
    private void recheckWeak() {
        if (weak.isEmpty()) return;
        int[] rfs = new int[weak.size()];
        for (int i = 0; i < rfs.length; i++) rfs[i] = weak.get(i).rf;
        scan(rfs, true);
    }

    private void scan(int[] rfs, boolean recheck) {
        if (engine == null || scanning) return;
        stopBroadband();
        closePanels();
        hideMessage();
        fade(banner, false);
        scanning = true;
        scanCancel = false;
        serial = -1;
        engine.stop();
        scrim.setAlpha(1f);
        scanFound.removeAllViews();
        scanTitle.setText(manualScanRf > 0 ? "Manual tune" : recheck ? "Checking weak broadcasts" : "Scanning for channels");
        scanDetail.setText(manualScanRf > 0 ? "Searching ATSC 1.0 and ATSC 3.0 on one channel"
                : recheck ? "Measuring the ATSC 3.0 signals the last scan could see"
                : "Searching ATSC 1.0 and ATSC 3.0 on every US channel");
        scanCount.setText("");
        scanHint.setText("Press Back to stop");
        scanProgress.setMax(rfs.length);
        scanProgress.setProgress(0);
        scanScreen.setAlpha(1f);
        scanScreen.setVisibility(View.VISIBLE);
        Engine e = engine;
        long t0 = SystemClock.uptimeMillis();
        worker.execute(() -> {
            List<Channel> found = new ArrayList<>();
            List<WeakBroadcast> seen = new ArrayList<>();
            List<Integer> scanned = new ArrayList<>();
            int done = 0;
            for (int rf : rfs) {
                if (scanCancel) break;
                int step = done, channel = rf;
                ui.post(() -> {
                    scanProgress.setProgress(step);
                    scanDetail.setText(String.format(Locale.US, "RF %d  ·  %d MHz", channel, Channel.hzFor(channel) / 1000000));
                });
                tunedRf = rf;
                String json = e.scan(Channel.hzFor(rf));
                List<Channel> here = Channel.fromScan(rf, json);
                WeakBroadcast w = WeakBroadcast.fromScan(rf, json, here.size());
                found.addAll(here);
                if (w != null) {
                    seen.add(w);
                    Log.i(TAG, "scan RF " + rf + ": ATSC 3.0 too weak to list, " + w.stage() + ", " + w.level());
                }
                scanned.add(rf);
                done++;
                int total = found.size(), weakCount = seen.size();
                ui.post(() -> scanFoundRf(channel, here, w, total, weakCount));
            }
            boolean cancelled = scanCancel;
            Log.i(TAG, "scan " + found.size() + " channels, " + seen.size() + " weak in " + (SystemClock.uptimeMillis() - t0) + " ms");
            ui.post(() -> {
                if (recheck) finishRecheck(found, seen, scanned);
                else finishScan(found, seen, cancelled);
            });
        });
    }

    private void scanFoundRf(int rf, List<Channel> here, WeakBroadcast w, int total, int weakCount) {
        String count = total == 1 ? "1 channel found" : total + " channels found";
        if (weakCount > 0) count += weakCount == 1 ? "  ·  1 weak broadcast" : "  ·  " + weakCount + " weak broadcasts";
        scanCount.setText(count);
        if (here.isEmpty() && w == null) return;
        LinearLayout line = Ui.row(this);
        TextView rfText = Ui.text(this, 15, Ui.TEXT_3, Ui.MEDIUM);
        rfText.setText(String.format(Locale.US, "RF %d", rf));
        rfText.setMinWidth(Ui.dp(this, 64));
        line.addView(rfText);
        TextView text = Ui.text(this, 17, Ui.TEXT, Ui.REGULAR);
        if (w != null) {
            TextView chip = Ui.chip(this, "WEAK");
            chip.setTextColor(Ui.FAIR);
            line.addView(chip, Ui.margins(this, 0, 0, 14, 0));
            text.setTextColor(Ui.TEXT_2);
            text.setText("ATSC 3.0 seen, too weak to watch  ·  " + w.stage() + "  ·  " + w.level());
        } else {
            StringBuilder names = new StringBuilder();
            for (Channel c : here) {
                if (names.length() > 0) names.append("   ");
                names.append(c.numberLabel()).append(' ').append(c.name);
            }
            line.addView(Ui.chip(this, here.get(0).standard == 3 ? "3.0" : "1.0"), Ui.margins(this, 0, 0, 14, 0));
            text.setText(names);
        }
        line.addView(text);
        scanFound.addView(line, 0, Ui.margins(this, 0, 0, 0, 10));
        while (scanFound.getChildCount() > 9) scanFound.removeViewAt(scanFound.getChildCount() - 1);
    }

    /** Settings line for the weak broadcasts of the last scan. */
    private String weakSummary() {
        if (weak.isEmpty()) return "None seen in the last scan";
        StringBuilder b = new StringBuilder();
        for (WeakBroadcast w : weak) {
            if (b.length() > 0) b.append('\n');
            b.append("RF ").append(w.rf).append("  ·  ")
                    .append(!Double.isNaN(w.snr) ? String.format(Locale.US, "SNR %.1f dB", w.snr) : "SNR too low to measure");
            if (Double.isNaN(w.snr) && !Double.isNaN(w.rssi)) b.append(String.format(Locale.US, "  ·  %.0f dBm", w.rssi));
            b.append("  ·  ").append(w.stage());
        }
        return b.append("\nOK  Signal details").toString();
    }

    private void finishRecheck(List<Channel> found, List<WeakBroadcast> seen, List<Integer> scanned) {
        scanning = false;
        List<WeakBroadcast> kept = new ArrayList<>();
        for (WeakBroadcast w : weak) if (!scanned.contains(w.rf)) kept.add(w);
        kept.addAll(seen);
        java.util.Collections.sort(kept, (a, b) -> Integer.compare(a.rf, b.rf));
        weak = kept;
        WeakBroadcast.save(this, weak);
        if (!found.isEmpty()) {
            List<Channel> merged = new ArrayList<>();
            for (Channel c : channels) if (!scanned.contains(c.rf)) merged.add(c);
            merged.addAll(found);
            java.util.Collections.sort(merged);
            channels = merged;
            Channel.save(this, channels);
            mapGuideServices();
            if (adapter != null) adapter.notifyDataSetChanged();
        }
        scanProgress.setProgress(scanProgress.getMax());
        fade(scanScreen, false);
        scrim.setAlpha(0f);
        if (!started || engine == null) return;
        Channel resume = current != null ? find(current.key()) : null;
        int manual = manualScanRf;
        manualScanRf = 0;
        if (manual > 0) {
            Channel first = null;
            for (Channel ch : found) if (ch.playable() && listed().contains(ch)) { first = find(ch.key()); break; }
            WeakBroadcast w = null;
            for (WeakBroadcast x : seen) if (x.rf == manual) w = x;
            updateSettings();
            if (first != null) {
                tune(first, SystemClock.uptimeMillis());
                return;
            }
            if (!channels.isEmpty()) tune(resume != null ? resume : firstPlayable(), SystemClock.uptimeMillis());
            openMenu();
            showMessage("RF " + manual, w != null ? "ATSC 3.0 seen, too weak to watch  ·  " + w.level() + "\nAdded to Weak broadcasts"
                    : !found.isEmpty() ? found.size() + (found.size() == 1 ? " channel" : " channels") + " found, none playable here"
                    : "No broadcast found", false);
            ui.postDelayed(this::hideMessage, 5000);
            return;
        }
        boolean page = weakAfterRecheck;
        weakAfterRecheck = false;
        if (page && !weak.isEmpty()) {
            weakList(Math.min(weakIndex, weak.size() - 1));
            return;
        }
        if (!channels.isEmpty()) tune(resume != null ? resume : firstPlayable(), SystemClock.uptimeMillis());
        updateSettings();
        openMenu();
    }

    /**
     * Weak Broadcasts: a full-screen list of the ATSC 3.0 RFs the last scan saw but couldn't list.
     * Opening one tunes that RF for its signaling alone (no picture or sound) and reads the
     * demodulator live: SNR and strength, bootstrap, preamble, L1-Basic, L1-Detail and the PLPs,
     * each against its required SNR. Back returns to the list, then to the channel and Settings.
     */
    private void weakList(int focus) {
        if (engine == null || weak.isEmpty() || (scanning && weakView.getVisibility() != View.VISIBLE)) return;
        if (weakView.getVisibility() != View.VISIBLE) {
            stopBroadband();
            closePanels();
            hideMessage();
            fade(banner, false);
            closeApp();
            scanning = true;          // Keeps the channel machinery (status, retunes, apps) out
            serial = -1;
            engine.stop();
            weakView.animate().cancel();
            weakView.setAlpha(1f);
            weakView.setVisibility(View.VISIBLE);
        } else if (weakShown != null) {
            weakShown = null;
            weakGen++;
            Engine e = engine;
            worker.execute(() -> { synchronized (engineLock) { e.stop(); } });
        }
        weakView.showList(weak, focus);
    }

    @Override public void weakOpen(int index) {
        if (engine == null || weak.isEmpty()) return;
        weakIndex = Math.floorMod(index, weak.size());
        WeakBroadcast w = weak.get(weakIndex);
        weakShown = w;
        weakStatus = null;
        weakReport = null;
        Channel probe = new Channel();
        probe.rf = w.rf;
        probe.hz = Channel.hzFor(w.rf);
        probe.standard = 3;
        probe.tsid = -1;
        Engine e = engine;
        int gen = ++weakGen;
        worker.execute(() -> {
            synchronized (engineLock) {
                if (weakGen != gen) return;
                tunedRf = w.rf;
                e.harvest(probe);
            }
            while (weakGen == gen) {
                Engine.Status st;
                synchronized (engineLock) { st = e.status(true, true); }
                ui.post(() -> {
                    if (weakGen != gen) return;
                    weakStatus = st;
                    if (st.report != null) weakReport = st.report;
                    updateWeakInfo();
                });
                SystemClock.sleep(400);
            }
        });
        updateWeakInfo();
        Log.i(TAG, "weak broadcast page: RF " + w.rf);
    }

    @Override public void weakRescan() {
        closeWeak(false);
        weakAfterRecheck = true;
        recheckWeak();
    }

    private void closeWeak(boolean resume) {
        if (weakView.getVisibility() != View.VISIBLE) return;
        weakShown = null;
        weakGen++;
        weakView.setVisibility(View.GONE);
        scanning = false;
        if (!resume || !started || engine == null) return;
        Channel back = current != null ? find(current.key()) : null;
        if (back != null || !channels.isEmpty()) tune(back != null ? back : firstPlayable(), SystemClock.uptimeMillis());
    }

    private void updateWeakInfo() {
        WeakBroadcast w = weakShown;
        if (w == null) return;
        Engine.Status s = weakStatus;
        String sq = s != null && s.locked && s.sqValid ? sqLabel(s.sq) + "%" : null;
        weakView.showDetail(w, s, weakReport, sq, weak.size() > 1);
    }



    private void finishScan(List<Channel> found, List<WeakBroadcast> seen, boolean cancelled) {
        scanning = false;
        if (!found.isEmpty() || !cancelled) {
            if (!found.isEmpty() || channels.isEmpty()) {
                java.util.Collections.sort(found);
                channels = found;
                weak = seen;
                WeakBroadcast.save(this, weak);
                Channel.save(this, channels);
                mapGuideServices();
                if (adapter != null) adapter.notifyDataSetChanged();
            }
        }
        scanProgress.setProgress(RF_ORDER.length);
        fade(scanScreen, false);
        scrim.setAlpha(0f);
        if (!started || engine == null) return;
        if (channels.isEmpty()) {
            showMessage("No channels found", "Check that the antenna is connected, then choose Scan for channels from the menu.", false);
            return;
        }
        Channel resume = current != null ? find(current.key()) : null;
        tune(resume != null ? resume : firstPlayable(), SystemClock.uptimeMillis());
    }

    // ------------------------------------------------------------ panels

    private boolean anyPanelOpen() {
        return listPanel.getVisibility() == View.VISIBLE || menuPanel.getVisibility() == View.VISIBLE
                || (avPanel != null && avPanel.getVisibility() == View.VISIBLE)
                || (dvrView != null && dvrView.getVisibility() == View.VISIBLE)
                || (recordingsView != null && recordingsView.getVisibility() == View.VISIBLE)
                || (weakView != null && weakView.getVisibility() == View.VISIBLE)
                || guideView.getVisibility() == View.VISIBLE;
    }

    private void closePanels() {
        monitoring = false;
        closeBar();
        fade(listPanel, false);
        fade(menuPanel, false);
        if (avPanel != null) fade(avPanel, false);
        fade(infoPanel, false);
        fade(dvrView, false);
        if (recordingsView != null && recordingsView.getVisibility() == View.VISIBLE) closeRecordings();
        if (guideView.getVisibility() == View.VISIBLE) closeGuide();
        wantSignal = banner.getVisibility() == View.VISIBLE;
    }

    private void openList() {
        if (monitoring) toggleInfo();
        if (channels.isEmpty()) { openMenu(); return; }
        closeBar();
        fade(menuPanel, false);
        fade(banner, false);
        hideMessage();
        adapter.notifyDataSetChanged();
        listCount.setText(adapter.getCount() + " channels");
        fade(listPanel, true);
        int at = current == null ? 0 : Math.max(0, adapter.rows.indexOf(current));
        list.requestFocus();
        list.setSelection(at);
        ui.removeCallbacks(hideBanner);
    }

    private void openMenu() {
        if (monitoring) toggleInfo();
        closeBar();
        fade(banner, false);
        fade(listPanel, false);
        hideMessage();
        updateSettings();
        fade(menuPanel, true);
        menuItems.getChildAt(0).requestFocus();
    }

    private void toggleInfo() {
        if (monitoring) {
            monitoring = false;
            fade(infoPanel, false);
            wantSignal = banner.getVisibility() == View.VISIBLE;
            return;
        }
        infoPage = infoOffset = 0;
        monitoring = wantSignal = true;
        closeBar();
        fade(banner, false);
        hideMessage();
        updateInfo();
        fade(infoPanel, true);
    }

    private void showBanner() {
        if (current == null || listPanel.getVisibility() == View.VISIBLE) return;
        updateBannerChips();
        updateBannerDetail();
        updateBannerNow();
        updateSignal();
        updateActions();
        fade(banner, true);
        wantSignal = true;
        ui.removeCallbacks(hideBanner);
        ui.postDelayed(hideBanner, barOpen ? BAR_MS : BANNER_MS);
    }

    private void updateBannerChips() {
        if (current == null) return;
        bannerChips.removeAllViews();
        List<String> chips = new ArrayList<>();
        chips.add(current.standard == 3 ? "ATSC 3.0" : "ATSC 1.0");
        if (badgesFromHeaders()) {
            for (String h : new String[]{headerRes, headerVideo, headerHdr, headerAudio}) if (!h.isEmpty()) chips.add(h);
        } else {
            if (firstFrame || videoHeight > 0 || streamSerial == serial) {
                String res = resolutionLabel();
                if (!res.isEmpty()) chips.add(res);
            }
            if (!videoLabelNow().isEmpty()) chips.add(videoLabelNow());
            if (!hdrLabelNow().isEmpty()) chips.add(hdrLabelNow());
            if (!audioLabelNow().isEmpty()) chips.add(audioLabelNow());
        }
        if (current.isProtected) chips.add("Protected");
        if (hasCaptions()) chips.add("CC");
        chips.add(current.internetOnly() ? "Internet" : "Broadcast");
        if (appEntry(current) != null && !current.internetOnly()) chips.add("Broadcast App");
        for (String c : chips) bannerChips.addView(Ui.chip(this, c), Ui.margins(this, 0, 0, 8, 0));
    }

    private String resolutionLabel() {
        if (current == null || !current.hasVideo()) return "";
        // The size the stream signals when known (also when this box can't decode it, 8K say),
        // else what the decoder puts out.
        int w = streamSerial == serial && streamHeight > 0 ? streamWidth : videoWidth;
        int h = streamSerial == serial && streamHeight > 0 ? streamHeight : videoHeight;
        if (h <= 0) return "";
        // p or i only from the stream itself (Player.onScan): the MPEG-2 sequence extension, the
        // H.264 or HEVC SPS. Nothing is assumed from the codec or the size; unknown shows neither.
        String scan = scanSerial == serial ? (progressiveScan ? "p" : "i") : "";
        return resolutionLabel(w, h, scan);
    }

    private static String resolutionLabel(int w, int h, String scan) {
        String tier = Player.VideoSupport.label(w, h);
        switch (tier) {
            case "8K": case "6K": case "5K": case "4K": return tier;
            case "QHD": return "QHD 1440" + scan;
            case "HD": return h >= 1080 ? "HD 1080" + scan : "HD 720" + scan;
            default: return "SD " + h + scan;
        }
    }

    private void updateBannerDetail() {
        if (current == null) return;
        String detail = String.format(Locale.US, "RF %d  ·  %d MHz", current.rf, current.hz / 1000000);
        if (firstFrame && firstFrameUptime >= zapPressUptime)
            detail += String.format(Locale.US, "  ·  on screen in %.2f s", (firstFrameUptime - zapPressUptime) / 1000.0);
        bannerDetail.setText(detail);
    }

    private static String plpLabel(Channel c) {
        if (c.plps.length == 0) return "auto";
        StringBuilder b = new StringBuilder();
        for (int id : c.plps) b.append(b.length() > 0 ? "," : "").append(id);
        return b.toString();
    }

    private int infoPages() { return current != null && current.standard == 3 ? 4 : 2; }   // 1.0: the multiplex

    private void updateInfo() {
        if (current == null) return;
        boolean mux = current.standard == 1 && infoPage == 1;
        showMux(mux);
        if (mux) { updateMux(); return; }
        Engine.Status s = lastStatus;
        String[][] rows = {
            {"Channel", current.numberLabel() + "  " + current.name},
            {"Signal", s == null ? "—" : (s.snrValid ? String.format(Locale.US, "%.2f dB SNR  ·  ", s.snr) : "")
                    + (s.locked ? "Locked" : "Acquiring")},
            {"Strength", s != null && s.rssiValid ? String.format(Locale.US, "%.1f dBm", s.rssi) : "—"},
            {"Symbol quality", s != null && s.locked && s.sqValid ? sqLabel(s.sq) + "%  ·  " + (s.sq >= 100 ? "No uncorrectable errors" : "Uncorrectable errors") : "—"},
            {"Frequency", String.format(Locale.US, "RF %d  ·  %.0f MHz", current.rf, current.hz / 1e6)},
            {"Transport", current.standard == 3
                    ? String.format(Locale.US, "ATSC 3.0  ·  BSID %d  ·  service %d  ·  PLP %s", current.tsid,
                            current.number, plpLabel(current))
                    : String.format(Locale.US, "%s  ·  TSID %d  ·  program %d", current.standardLabel(),
                            current.tsid, current.number)},
            {"Video", !current.hasVideo() ? "None" : videoLabelNow() + (hdrLabelNow().isEmpty() ? "" : " " + hdrLabelNow())
                    + (streamSerial == serial && streamHeight > 0 ? "  ·  " + streamWidth + "×" + streamHeight
                            + (scanSerial == serial ? (progressiveScan ? "p" : "i") : "")
                       : videoHeight > 0 ? "  ·  " + videoWidth + "×" + videoHeight : "")
                    + (current.standard == 3 ? "  ·  ROUTE/DASH" : "  ·  PID " + current.vpid)},
            {"Frames", player != null && current.hasVideo() ? player.frameReport() : "—"},
            {"Audio", current.standard == 3 ? audioLabelNow()
                    : current.atype == 0 ? "None" : String.format(Locale.US, "%s  ·  PID %d", audioLabelNow(), current.apid)},
            {"Channel change", firstFrame ? (firstFrameUptime - zapPressUptime) + " ms, button to picture" : "—"},
            {"Engine", s == null ? "—" : String.format(Locale.US, "%s  ·  tuned %d  ·  keyframe %d  ·  audio %d ms",
                    s.sameMultiplex ? "Same multiplex" : "Retuned", s.msTuned, s.msVideo, s.msAudio)},
            {"Bitrate", liveRate(s, true)},
            {current.standard == 3 ? "IP delivered" : "Multiplex", liveRate(s, false)},
            {"Delivery", broadband != null ? "Broadcast MPD · Internet A/V" : current.standard == 3 ? "ALP / ROUTE" : "8-VSB  ·  MPEG-TS"},
            current.standard == 3 ? serviceAddress(s)
                    : new String[]{"TS continuity", s == null ? "—" : s.continuityErrors + " errors"},
            {"Receiver", report == null ? "—" : report.receiver},
        };
        if (current.standard == 1) {   // the multiplex has its own page
            List<String[]> keep = new ArrayList<>();
            for (String[] r : rows) if (!r[0].equals("Multiplex") && !r[0].equals("TS continuity")) keep.add(r);
            rows = keep.toArray(new String[0][]);
        }
        String[] titles = {"Signal and Stream Information", "Bootstrap & L1", "Physical layer pipes", "L1 preamble"};
        if (infoPage > 0) {
            List<String[]> details = new ArrayList<>();
            details.add(rows[0]); details.add(rows[1]); details.add(rows[2]); details.add(rows[3]);
            if (report != null) {
                if (infoPage == 1) details.addAll(report.physical);
                if (infoPage == 2) details.addAll(report.pipes);
                if (infoPage == 3 && report.wire != null) {
                    for (int i = 0; i < report.wire.length(); i += 32)
                        details.add(new String[]{i == 0 ? "Base64 · CRC OK" : "", report.wire.substring(i,
                                Math.min(i + 32, report.wire.length()))});
                }
            }
            if (details.size() == 4) details.add(new String[]{"Status", "Waiting for signaling"});
            rows = details.toArray(new String[0][]);
        }
        renderInfo(titles[infoPage], rows, s, infoPages(), "");
    }

    /** Signal Info's ATSC 1.0 multiplex page instead of its rows: wider, drawn by MuxView. */
    private void showMux(boolean on) {
        if ((muxView.getVisibility() == View.VISIBLE) == on) return;
        muxView.setVisibility(on ? View.VISIBLE : View.GONE);
        if (on) for (TextView[] views : infoRows) ((View) views[0].getParent()).setVisibility(View.GONE);
        ViewGroup.LayoutParams p = infoPanel.getLayoutParams();
        p.width = Ui.dp(this, on ? 860 : 558);
        infoPanel.setLayoutParams(p);
    }

    private void updateMux() {
        infoTitle.setText("Multiplex  ·  RF " + current.rf);
        Engine e = engine;
        muxView.update(e == null ? "" : e.pids(), lastStatus, channels, current);
        muxView.setOffset(infoOffset);
        infoOffset = muxView.offset();
        infoHint.setText("←  2 / 2  →      " + (muxView.rowCount() > muxView.visibleRows() ? "↑ ↓  Scroll      " : "")
                + "Back  Close");
    }

    /**
     * Live bitrates over the last 1 s window, measured from the packets as they arrive (native
     * bitrate.h), never from segment sizes. ATSC 1.0 windows are timed by the stream's PCR.
     */
    private String liveRate(Engine.Status s, boolean program) {
        if (program) {
            if (s == null) return "—";
            boolean video = current.hasVideo();
            if ((video && s.mediaVideo < 0) || s.mediaAudio < 0) return s.locked ? "Measuring…" : "—";
            return (video ? "Video " + rate(s.mediaVideo) + "  ·  " : "") + "Audio " + rate(s.mediaAudio)
                    + (video ? "  ·  total " + rate(s.mediaVideo + s.mediaAudio) : "");
        }
        if (s == null || s.rateClock == 0) return s != null && s.locked ? "Measuring…" : "—";
        String window = String.format(Locale.US, "%.3f s %s", s.rateSeconds, s.rateClock == 1 ? "PCR window" : "window");
        return current.standard == 3
                ? rate(s.rateAll) + "  ·  signaling " + rate(s.rateSignaling) + "  ·  " + window
                : rate(s.rateAll) + "  ·  " + rate(s.ratePayload) + " without nulls  ·  PSI/PSIP " + rate(s.rateSignaling) + "  ·  " + window;
    }

    private static String rate(double bps) {
        return bps >= 1e6 ? String.format(Locale.US, "%.2f Mbps", bps / 1e6) : String.format(Locale.US, "%.0f Kbps", bps / 1e3);
    }

    /** Fills the Signal Info panel: title, rows (label, value), page and scroll hints. */
    private void renderInfo(String title, String[][] rows, Engine.Status s, int pages, String extraHint) {
        infoTitle.setText(title);
        int visible = infoPage == 2 ? 9 : infoRows.size();
        infoOffset = Math.min(infoOffset, Math.max(0, rows.length - visible));
        infoHint.setText((pages == 1 ? "" : "←  " + (infoPage + 1) + " / " + pages + "  →      ")
                + (rows.length > visible ? "↑ ↓  Scroll      " : "") + extraHint + "Back  Close");
        for (int i = 0; i < infoRows.size(); i++) {
            TextView[] views = infoRows.get(i);
            int at = i + infoOffset;
            boolean show = i < visible && at < rows.length;
            ((View)views[0].getParent()).setVisibility(show ? View.VISIBLE : View.GONE);
            if (!show) continue;
            views[0].setText(rows[at][0]);
            views[1].setTypeface(infoPage == 3 && at >= 4 ? Ui.MONO : Ui.REGULAR);
            views[1].setText(rows[at][1]);
            views[1].setTextColor(rows[at][0].equals("Signal") && s != null
                    ? s.locked ? Ui.GOOD : s.snrValid ? Ui.FAIR : Ui.POOR : Ui.TEXT);
        }
    }

    /** 100 only when nothing failed; otherwise one decimal, so 99.96 never reads as 100. */
    private static String sqLabel(double sq) {
        if (sq >= 100) return "100";
        return String.format(Locale.US, "%.1f", Math.min(99.9, Math.max(0, Math.floor(sq * 10) / 10)));
    }

    private String[] serviceAddress(Engine.Status status) {
        LiveDash stream = broadband;
        if (stream != null) {
            String peer = stream.peer();
            return new String[]{"Unicast · HTTPS", peer.isEmpty() ? "Connecting…" : peer};
        }
        if (status != null && !status.multicast.isEmpty())
            return new String[]{"Multicast · UDP", status.multicast};
        if (status != null && !status.signaling.isEmpty())
            return new String[]{"SLS · UDP", status.signaling};
        return new String[]{"Multicast · UDP", "Waiting for signaling"};
    }

    // The Amlogic video plane can blank Android screenshots. Expose only
    // player diagnostics to the standard activity dump for hardware testing.
    @Override public void dump(String prefix, java.io.FileDescriptor fd, java.io.PrintWriter writer, String[] args) {
        if (args == null || !java.util.Arrays.asList(args).contains("--x1")) {
            super.dump(prefix, fd, writer, args);
            return;
        }
        writer.println(prefix + "Channel " + current + "  first picture " + firstFrame);
        if (current != null && current.standard == 3)
            writer.println(prefix + android.text.TextUtils.join(" ", serviceAddress(lastStatus)));
        if (lastStatus != null) writer.println(prefix + "Rate " + Math.round(bitrate)
                + " b/s " + (lastStatus.tsBps > 0 ? "PCR" : "USB") + "  TS errors " + lastStatus.continuityErrors);
        writer.println(prefix + Internet.INSTANCE.summary());
        if (message != null && message.getVisibility() == View.VISIBLE)
            writer.println(prefix + messageTitle.getText() + " " + messageDetail.getText());
    }

    private void showMessage(String title, String detail, boolean spinner) {
        if (monitoring && spinner) return;
        if (guideView != null && guideView.getVisibility() == View.VISIBLE) return;   // The guide is in front.
        messageTitle.setVisibility(title == null ? View.GONE : View.VISIBLE);
        messageTitle.setText(title == null ? "" : title);
        messageDetail.setText(detail);
        messageSpinner.setVisibility(spinner ? View.VISIBLE : View.GONE);
        fade(message, true);
    }

    private void hideMessage() {
        if (message.getVisibility() == View.VISIBLE) fade(message, false);
    }

    private static void fade(View v, boolean show) {
        v.animate().cancel();
        if (show) {
            if (v.getVisibility() != View.VISIBLE) {
                v.setAlpha(0f);
                v.setTranslationY(v.getResources().getDisplayMetrics().density * 8);
                v.setVisibility(View.VISIBLE);
            }
            v.animate().alpha(1f).translationY(0).setDuration(140).withEndAction(null).start();
        } else if (v.getVisibility() == View.VISIBLE) {
            v.animate().alpha(0f).setDuration(160).withEndAction(() -> v.setVisibility(View.GONE)).start();
        }
    }

    // ------------------------------------------------------------ views

    private FrameLayout.LayoutParams frame(int w, int h, int gravity) {
        return new FrameLayout.LayoutParams(w, h, gravity);
    }

    private void buildViews() {
        Context c = this;
        int m = ViewGroup.LayoutParams.MATCH_PARENT, w = ViewGroup.LayoutParams.WRAP_CONTENT;
        root = new FrameLayout(c);
        root.setBackgroundColor(Color.BLACK);
        root.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> fitVideo());

        videoBox = new FrameLayout(c);
        surfaceView = new SurfaceView(c);
        surfaceView.getHolder().addCallback(this);
        videoBox.addView(surfaceView, frame(m, m, Gravity.CENTER));
        captions = new Captions(c);
        captions.setSeenListener(this::onCaptionServicesSeen);
        videoBox.addView(captions, frame(m, m, Gravity.CENTER));
        root.addView(videoBox, frame(m, m, Gravity.NO_GRAVITY));

        scrim = new View(c);
        scrim.setBackgroundColor(Color.BLACK);
        scrim.setAlpha(0f);
        root.addView(scrim, frame(m, m, Gravity.NO_GRAVITY));

        // Broadcaster app: over the picture, under every receiver control.
        app = new BroadcasterApp(c, this);
        app.setPackages(packages);
        root.addView(app, frame(m, m, Gravity.NO_GRAVITY));

        // Banner, as in The Offline App X1's player: show and channel over a top gradient with the
        // clock and signal at the right; OK or → adds the action row over a bottom gradient.
        FrameLayout chrome = new FrameLayout(c);
        banner = Ui.column(c);   // The fading container; its children are the top and bottom bars.
        LinearLayout top = Ui.row(c);
        top.setGravity(Gravity.TOP);
        top.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xC7000000, 0x80000000, 0x00000000}));
        top.setPadding(Ui.dp(c, 54), Ui.dp(c, 38), Ui.dp(c, 54), Ui.dp(c, 70));
        LinearLayout middle = Ui.column(c);
        bannerNow = Ui.text(c, 22, Ui.TEXT, Ui.BOLD);   // The show; the channel name when there's no guide.
        middle.addView(bannerNow);
        LinearLayout line = Ui.row(c);
        bannerNumber = Ui.text(c, 16, 0xB8FFFFFF, Ui.MEDIUM);
        line.addView(bannerNumber);
        bannerName = Ui.text(c, 16, 0xB8FFFFFF, Ui.MEDIUM);
        line.addView(bannerName, Ui.margins(c, 8, 0, 0, 0));
        middle.addView(line, Ui.margins(c, 0, 7, 0, 0));
        bannerProgress = new ProgressBar(c, null, android.R.attr.progressBarStyleHorizontal);
        bannerProgress.setMax(1000);
        bannerProgress.setProgressTintList(android.content.res.ColorStateList.valueOf(Ui.ACCENT));
        bannerProgress.setProgressBackgroundTintList(android.content.res.ColorStateList.valueOf(0x40FFFFFF));
        bannerProgress.setVisibility(View.GONE);
        LinearLayout.LayoutParams pp = new LinearLayout.LayoutParams(Ui.dp(c, 380), Ui.dp(c, 4));
        pp.setMargins(0, Ui.dp(c, 12), 0, 0);
        middle.addView(bannerProgress, pp);
        bannerChips = Ui.row(c);
        middle.addView(bannerChips, Ui.margins(c, 0, 12, 0, 0));
        bannerDetail = Ui.text(c, 13, Ui.TEXT_3, Ui.REGULAR);
        middle.addView(bannerDetail, Ui.margins(c, 0, 10, 0, 0));
        top.addView(middle, new LinearLayout.LayoutParams(0, w, 1));
        LinearLayout right = Ui.column(c);
        right.setGravity(Gravity.END);
        bannerClock = Ui.text(c, 22, Ui.TEXT, Ui.BOLD);
        right.addView(bannerClock, Ui.wrap());
        LinearLayout signal = Ui.row(c);
        bannerSnr = Ui.text(c, 15, Ui.TEXT_2, Ui.MEDIUM);
        signal.addView(bannerSnr, Ui.margins(c, 0, 0, 10, 0));
        bannerBars = new Ui.SignalBars(c);
        signal.addView(bannerBars, new LinearLayout.LayoutParams(Ui.dp(c, 28), Ui.dp(c, 16)));
        right.addView(signal, Ui.margins(c, 0, 12, 0, 0));
        bannerSq = Ui.text(c, 15, Ui.TEXT_2, Ui.MEDIUM);   // Symbol quality, under the SNR
        bannerSq.setVisibility(View.GONE);
        right.addView(bannerSq, Ui.margins(c, 0, 6, 0, 0));
        top.addView(right);
        chrome.addView(top, frame(m, w, Gravity.TOP));

        LinearLayout bottom = Ui.row(c);
        bottom.setBackground(new GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP,
                new int[]{0xB3000000, 0x59000000, 0x00000000}));
        bottom.setPadding(Ui.dp(c, 54), Ui.dp(c, 60), Ui.dp(c, 54), Ui.dp(c, 40));
        actions = Ui.row(c);
        actions.setVisibility(View.GONE);
        actionWatch = addAction(c, "Watch in GTMedia", () -> { if (current != null && current.hasWatchTarget()) { closeBar(); handoff(current); } });
        actionGuide = addAction(c, "Guide", this::openGuide);
        actionRecord = addAction(c, "Record", this::toggleRecord);
        addAction(c, "Recordings", this::openRecordings);
        addAction(c, "Channels", this::openList);
        actionApp = addAction(c, "Broadcast App", () -> onBroadcasterApp(current));
        addAction(c, "Audio & CC", this::openAv);
        addAction(c, "Signal Info", () -> { closeBar(); toggleInfo(); });
        actionSettings = addAction(c, "Settings", this::openMenu);
        bottom.addView(actions, new LinearLayout.LayoutParams(0, w, 1));
        bannerHint = Ui.text(c, 15, Ui.TEXT_2, Ui.MEDIUM);
        bannerHint.setText("OK  Guide & More");
        bannerHint.setBackground(Ui.rounded(c, Ui.REST, 12, 0));
        bannerHint.setPadding(Ui.dp(c, 16), Ui.dp(c, 9), Ui.dp(c, 16), Ui.dp(c, 9));
        bottom.addView(bannerHint);
        chrome.addView(bottom, frame(m, w, Gravity.BOTTOM));
        banner.addView(chrome, new LinearLayout.LayoutParams(m, m));
        banner.setVisibility(View.GONE);
        root.addView(banner, frame(m, m, Gravity.NO_GRAVITY));

        // Number entry.
        entry = Ui.text(c, 56, Ui.TEXT, Ui.MEDIUM);
        entry.setBackground(Ui.panel(c));
        entry.setPadding(Ui.dp(c, 30), Ui.dp(c, 18), Ui.dp(c, 30), Ui.dp(c, 18));
        entry.setVisibility(View.GONE);
        FrameLayout.LayoutParams ep = frame(w, w, Gravity.CENTER_VERTICAL | Gravity.END);
        ep.setMargins(0, 0, Ui.dp(c, 54), 0);
        root.addView(entry, ep);

        // Center message.
        message = Ui.column(c);
        message.setGravity(Gravity.CENTER_HORIZONTAL);
        message.setBackground(Ui.panel(c));
        message.setPadding(Ui.dp(c, 36), Ui.dp(c, 26), Ui.dp(c, 36), Ui.dp(c, 26));
        messageSpinner = new ProgressBar(c);
        messageSpinner.setIndeterminateTintList(android.content.res.ColorStateList.valueOf(Ui.ACCENT));
        message.addView(messageSpinner, new LinearLayout.LayoutParams(Ui.dp(c, 36), Ui.dp(c, 36)));
        messageTitle = Ui.text(c, 24, Ui.TEXT, Ui.BOLD);
        message.addView(messageTitle, Ui.margins(c, 0, 8, 0, 0));
        messageDetail = Ui.text(c, 17, Ui.TEXT_2, Ui.REGULAR);
        messageDetail.setSingleLine(false);
        messageDetail.setMaxLines(4);
        messageDetail.setGravity(Gravity.CENTER_HORIZONTAL);
        messageDetail.setMaxWidth(Ui.dp(c, 560));
        message.addView(messageDetail, Ui.margins(c, 0, 10, 0, 0));
        message.setVisibility(View.GONE);
        root.addView(message, frame(w, w, Gravity.CENTER));

        buildList(c);
        buildInfo(c);
        buildMenu(c);
        buildScan(c);
    }

    private void buildList(Context c) {
        listPanel = Ui.column(c);
        listPanel.setBackground(Ui.panel(c));
        listPanel.setPadding(Ui.dp(c, 18), Ui.dp(c, 24), Ui.dp(c, 18), Ui.dp(c, 18));
        LinearLayout header = Ui.row(c);
        header.setPadding(Ui.dp(c, 14), 0, Ui.dp(c, 14), Ui.dp(c, 14));
        TextView title = Ui.text(c, 26, Ui.TEXT, Ui.BOLD);
        title.setText("Channels");
        header.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        listCount = Ui.text(c, 15, Ui.TEXT_3, Ui.REGULAR);
        header.addView(listCount);
        listPanel.addView(header);
        list = new ListView(c);
        list.setDivider(null);
        list.setSelector(Ui.rounded(c, Ui.TEXT, 12, 0));
        list.setDrawSelectorOnTop(false);
        list.setVerticalScrollBarEnabled(false);
        list.setItemsCanFocus(false);
        adapter = new ChannelAdapter();
        list.setAdapter(adapter);
        list.setOnItemClickListener((AdapterView<?> parent, View view, int position, long id) -> {
            Channel ch = (Channel) adapter.getItem(position);
            requestTune(ch, SystemClock.uptimeMillis());
        });
        list.setOnItemLongClickListener((AdapterView<?> parent, View view, int position, long id) -> {
            Channel ch = (Channel) adapter.getItem(position);
            toggleHidden(ch);
            adapter.notifyDataSetChanged();
            if (guideView.getVisibility() == View.VISIBLE) guideView.open(guideListed(), current);
            Toast.makeText(this, ch.numberLabel() + " " + ch.name + (isHidden(ch)
                    ? " hidden from the guide" : " back in the guide"), Toast.LENGTH_SHORT).show();
            return true;
        });
        listPanel.addView(list, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        TextView hint = Ui.text(c, 13, Ui.TEXT_3, Ui.REGULAR);
        hint.setText("OK to watch  ·  Hold OK to hide or show in the guide  ·  Back to close");
        hint.setSingleLine(false);   // two lines on the narrow panel
        hint.setPadding(Ui.dp(c, 14), Ui.dp(c, 12), 0, 0);
        listPanel.addView(hint);
        FrameLayout.LayoutParams p = frame(Ui.dp(c, 470), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.START);
        p.setMargins(Ui.dp(c, 40), Ui.dp(c, 36), 0, Ui.dp(c, 36));
        listPanel.setVisibility(View.GONE);
        root.addView(listPanel, p);
    }

    private final class ChannelAdapter extends BaseAdapter {
        List<Channel> rows = new ArrayList<>();
        @Override public void notifyDataSetChanged() { rows = listed(); super.notifyDataSetChanged(); }
        @Override public int getCount() { return rows.size(); }
        @Override public Object getItem(int i) { return rows.get(i); }
        @Override public long getItemId(int i) { return i; }

        @Override public View getView(int i, View view, ViewGroup parent) {
            Context c = MainActivity.this;
            if (view == null) {
                LinearLayout row = Ui.row(c);
                row.setPadding(Ui.dp(c, 14), Ui.dp(c, 12), Ui.dp(c, 14), Ui.dp(c, 12));
                TextView now = Ui.text(c, 12, Ui.ACCENT, Ui.MEDIUM);
                now.setText("●");
                now.setMinWidth(Ui.dp(c, 18));
                row.addView(now);
                TextView number = Ui.text(c, 21, Ui.TEXT, Ui.MEDIUM);
                number.setMinWidth(Ui.dp(c, 78));
                row.addView(number);
                TextView name = Ui.text(c, 19, Ui.TEXT, Ui.REGULAR);
                name.setSingleLine(true);
                name.setEllipsize(android.text.TextUtils.TruncateAt.END);
                name.setPadding(0, 0, Ui.dp(c, 12), 0);
                row.addView(name, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
                TextView badge = Ui.text(c, 13, Ui.TEXT_3, Ui.MEDIUM);
                row.addView(badge);
                for (TextView t : new TextView[]{now, number, name, badge}) t.setDuplicateParentStateEnabled(true);
                number.setTextColor(Ui.onFocus(Ui.TEXT));
                name.setTextColor(Ui.onFocus(Ui.TEXT));
                badge.setTextColor(Ui.onFocus(Ui.TEXT_3));
                row.setTag(new TextView[]{now, number, name, badge});
                view = row;
            }
            TextView[] t = (TextView[]) view.getTag();
            Channel ch = rows.get(i);
            view.setAlpha(reachable(ch) ? 1f : 0.35f);   // a recording holds the tuner on its RF
            t[0].setVisibility(ch == current ? View.VISIBLE : View.INVISIBLE);
            t[1].setText(ch.numberLabel());
            Guide.Program now = guide.now(ch.numberLabel(), ch.standard == 3, System.currentTimeMillis() / 1000);
            if (now == null) t[2].setText(ch.name);
            else {
                android.text.SpannableStringBuilder b = new android.text.SpannableStringBuilder(ch.name);
                int at = b.length();
                b.append("   ").append(now.title);
                b.setSpan(new android.text.style.RelativeSizeSpan(0.85f), at, b.length(), 0);
                t[2].setText(b);
            }
            boolean hidden = isHidden(ch);
            for (int k = 1; k <= 2; k++) t[k].setPaintFlags(hidden ? t[k].getPaintFlags() | android.graphics.Paint.STRIKE_THRU_TEXT_FLAG
                    : t[k].getPaintFlags() & ~android.graphics.Paint.STRIKE_THRU_TEXT_FLAG);
            String badge = hidden ? "Hidden" : ch.isProtected ? "Protected" : ch.internetOnly() ? "Internet"
                    : ch.standard == 3 ? "ATSC 3.0" : ch.vtype == 0 ? "Audio" : "";
            t[3].setText(badge);
            float alpha = hidden ? 0.5f : ch.playable() || canWatch(ch) || ch.internetOnly() ? 1f : 0.45f;
            t[1].setAlpha(alpha);
            t[2].setAlpha(alpha);
            return view;
        }
    }

    private void buildInfo(Context c) {
        infoPanel = Ui.column(c);
        infoPanel.setBackground(Ui.panel(c));
        infoPanel.setPadding(Ui.dp(c, 28), Ui.dp(c, 24), Ui.dp(c, 28), Ui.dp(c, 24));
        infoTitle = Ui.text(c, 26, Ui.TEXT, Ui.BOLD);
        infoTitle.setText("Signal and Stream Information");
        infoPanel.addView(infoTitle, Ui.margins(c, 0, 0, 0, 16));
        for (int i = 0; i < 15; i++) {
            LinearLayout row = Ui.row(c);
            row.setGravity(Gravity.TOP);
            TextView label = Ui.text(c, 14, Ui.TEXT_3, Ui.MEDIUM);
            row.addView(label, new LinearLayout.LayoutParams(Ui.dp(c, 132), ViewGroup.LayoutParams.WRAP_CONTENT));
            TextView value = Ui.text(c, 16, Ui.TEXT, Ui.REGULAR);
            value.setSingleLine(false);
            value.setMaxLines(2);
            row.addView(value, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            rp.setMargins(0, 0, 0, Ui.dp(c, 9));
            infoPanel.addView(row, rp);
            infoRows.add(new TextView[]{label, value});
        }
        muxView = new MuxView(c);
        muxView.setVisibility(View.GONE);
        infoPanel.addView(muxView, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(c, 500)));
        infoHint = Ui.text(c, 14, Ui.TEXT_2, Ui.MEDIUM);
        infoPanel.addView(infoHint, Ui.margins(c, 0, 10, 0, 0));
        FrameLayout.LayoutParams p = frame(Ui.dp(c, 558), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.END | Gravity.TOP);
        p.setMargins(0, Ui.dp(c, 36), Ui.dp(c, 40), 0);
        infoPanel.setVisibility(View.GONE);
        root.addView(infoPanel, p);
    }

    private TextView addAction(Context c, String label, Runnable action) {
        TextView b = Ui.text(c, 19, Ui.TEXT, Ui.MEDIUM);
        b.setText(label);
        b.setTextColor(Ui.onFocus(Ui.TEXT));
        b.setGravity(Gravity.CENTER);
        b.setFocusable(true);
        b.setBackground(Ui.pill(c));
        b.setPadding(Ui.dp(c, 24), Ui.dp(c, 12), Ui.dp(c, 24), Ui.dp(c, 12));
        b.setOnClickListener(v -> { bumpBar(); action.run(); });
        b.setOnFocusChangeListener((v, has) -> { if (has) bumpBar(); });
        actions.addView(b, Ui.margins(c, 0, 0, 14, 0));
        return b;
    }

    private final List<Runnable> settingValues = new ArrayList<>();

    private void buildMenu(Context c) {
        menuPanel = Ui.column(c);
        menuPanel.setBackground(Ui.panel(c));
        menuPanel.setPadding(Ui.dp(c, 12), Ui.dp(c, 30), Ui.dp(c, 12), Ui.dp(c, 22));
        TextView title = Ui.text(c, 26, Ui.TEXT, Ui.BOLD);
        title.setText("Settings");
        title.setPadding(Ui.dp(c, 28), 0, 0, Ui.dp(c, 16));
        menuPanel.addView(title);
        // More settings than the screen is tall: they scroll, with room at the sides and ends
        // for a focused row's lift.
        android.widget.ScrollView scroll = new android.widget.ScrollView(c);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setClipToPadding(false);
        scroll.setPadding(Ui.dp(c, 10), Ui.dp(c, 6), Ui.dp(c, 10), Ui.dp(c, 6));
        menuItems = Ui.column(c);
        scroll.addView(menuItems);
        menuPanel.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        addSetting(c, "Picture shape", () -> fill169() ? "16:9 full screen" : "As broadcast", () -> {
            prefs.edit().putBoolean("fill169", !fill169()).apply();
            fitVideo();
        });
        addSetting(c, "Internet services", () -> Internet.INSTANCE.enabled ? "On  ·  apps, artwork, internet channels"
                : "Off  ·  apps and artwork that are broadcast", this::toggleInternet);
        appsSetting = addSetting(c, "Broadcast apps", () -> appsAuto() ? "Start with the channel" : "Only when I choose Broadcast App", () -> {
            prefs.edit().putBoolean("appsAuto", !appsAuto()).apply();
            if (!appsAuto() && !app.focused()) closeApp();
            else maybeStartApp();
        });
        activitySetting = addSetting(c, "Internet activity", () -> Internet.INSTANCE.summary(), () -> { closePanels(); internetView.open(); });
        addSetting(c, "Recording format", () -> dvr.mkv() ? "ATSC 3.0 as .mkv  ·  ATSC 1.0 as .ts"
                : "ATSC 3.0 as .mp4  ·  ATSC 1.0 as .ts", () -> dvr.setMkv(!dvr.mkv()));
        addSetting(c, "Recording storage", () -> { Dvr.Location l = dvr.location(); return l.label + "  ·  " + Dvr.size(l.free) + " free"; },
                () -> { closePanels(); dvrView.showStorage(dvr); fade(dvrView, true); });
        addSetting(c, "Update guide", () -> "Read every station's listings (about a minute)", this::startGuideUpdate);
        addSetting(c, "Scan for channels", () -> channels.size() + " channels saved", this::startScan);
        addSetting(c, "Weak broadcasts", this::weakSummary, () -> weakList(0));
        addSetting(c, "Home network", () -> LanService.enabled(this)
                ? "On  ·  DLNA live TV and recordings  ·  network drive http://" + LanServer.address() + ":" + LanServer.PORT + "/dav/"
                : "Off", () -> {
            prefs.edit().putBoolean("lan", !LanService.enabled(this)).commit();
            LanService.sync(this);
        });
        View manual = addSetting(c, "Manual tune", this::manualSummary, () -> manualTune(manualRf()));
        manual.setOnKeyListener((v, code, ev) -> {
            if (code != KeyEvent.KEYCODE_DPAD_LEFT && code != KeyEvent.KEYCODE_DPAD_RIGHT) return false;
            if (ev.getAction() == KeyEvent.ACTION_DOWN) {
                int rf = manualRf() + (code == KeyEvent.KEYCODE_DPAD_RIGHT ? 1 : -1);
                prefs.edit().putInt("manual_rf", rf > Channel.MAX_RF ? 2 : rf < 2 ? Channel.MAX_RF : rf).apply();
                updateSettings();
            }
            return true;
        });
        addSetting(c, "Exit X1 TV", () -> "", this::finish);
        TextView hint = Ui.text(c, 14, Ui.TEXT_3, Ui.REGULAR);
        hint.setText("OK  Change    ·    Back  Close");
        hint.setPadding(Ui.dp(c, 28), Ui.dp(c, 14), 0, 0);
        menuPanel.addView(hint);
        FrameLayout.LayoutParams p = frame(Ui.dp(c, 480), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END | Gravity.CENTER_VERTICAL);
        p.setMargins(0, Ui.dp(c, 36), Ui.dp(c, 54), Ui.dp(c, 36));
        menuPanel.setVisibility(View.GONE);
        root.addView(menuPanel, p);
        buildAv(c);

        guideView = new GuideView(c, guide, this);
        guideView.setVisibility(View.GONE);
        root.addView(guideView, frame(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.NO_GRAVITY));
        internetView = new InternetView(c);
        root.addView(internetView, frame(Ui.dp(c, 860), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        weakView = new WeakBroadcastView(c, this);
        root.addView(weakView, frame(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.NO_GRAVITY));
        recordingsView = new RecordingsView(c, this);
        root.addView(recordingsView, frame(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.NO_GRAVITY));
        dvrView = new DvrView(c, this);
        root.addView(dvrView, frame(Ui.dp(c, 760), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        playbackBar = new PlaybackBar(c);
        FrameLayout.LayoutParams pb = frame(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        pb.setMargins(Ui.dp(c, 54), 0, Ui.dp(c, 54), Ui.dp(c, 40));
        root.addView(playbackBar, pb);
    }

    private void updateSettings() {
        for (Runnable r : settingValues) r.run();
        // Offline, the apps setting only shows once an app has come over the air.
        if (appsSetting != null) appsSetting.setVisibility(Internet.INSTANCE.enabled || packages.any() ? View.VISIBLE : View.GONE);
        if (activitySetting != null) activitySetting.setVisibility(Internet.INSTANCE.enabled ? View.VISIBLE : View.GONE);
    }

    private void toggleInternet() {
        boolean enabled = !Internet.INSTANCE.enabled;
        Internet.INSTANCE.enabled = enabled;
        prefs.edit().putBoolean("internet", enabled).commit();   // written now: a privacy switch must survive a kill
        if (!enabled) closeApp();
        updateSettings();
        if (adapter != null) adapter.notifyDataSetChanged();
        if (guideView.getVisibility() == View.VISIBLE) { guideView.open(guideListed(), current); guideView.internetChanged(); }
        if (recordingsView.getVisibility() == View.VISIBLE) recordingsView.refresh();
        Channel gone = current != null && !enabled && !listed().contains(current) ? current : null;
        if (gone != null) {   // An internet channel was on: go to one that's still listed
            closePanels();
            Channel next = null;
            for (Channel c : listed()) if (c.playable()) { next = c; break; }
            if (next != null) tune(next, SystemClock.uptimeMillis());
        } else if (current != null && current.broadband()) {
            closePanels();
            tune(current, SystemClock.uptimeMillis());
        } else maybeStartApp();
        updateActions();
        updateBannerChips();
    }

    private View addSetting(Context c, String label, java.util.concurrent.Callable<String> value, Runnable action) {
        LinearLayout item = Ui.column(c);
        item.setFocusable(true);
        item.setBackground(Ui.focusable(c, 14));
        item.setPadding(Ui.dp(c, 18), Ui.dp(c, 14), Ui.dp(c, 18), Ui.dp(c, 14));
        TextView t = Ui.text(c, 19, Ui.TEXT, Ui.MEDIUM);
        t.setText(label);
        t.setDuplicateParentStateEnabled(true);
        t.setTextColor(Ui.onFocus(Ui.TEXT));
        item.addView(t);
        TextView v = Ui.text(c, 15, Ui.TEXT_2, Ui.REGULAR);
        v.setDuplicateParentStateEnabled(true);
        v.setTextColor(Ui.onFocus(Ui.TEXT_2));
        v.setSingleLine(false);            // Wraps instead of cutting off
        v.setMaxLines(8);
        v.setLineSpacing(Ui.dp(c, 3), 1f);
        item.addView(v, Ui.margins(c, 0, 5, 0, 0));
        Runnable refresh = () -> {
            String text;
            try { text = value.call(); } catch (Exception e) { text = ""; }
            v.setText(text);
            v.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
        };
        refresh.run();
        settingValues.add(refresh);
        item.setOnClickListener(x -> { action.run(); updateSettings(); });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, Ui.dp(c, 6));
        menuItems.addView(item, lp);
        return item;
    }

    private void buildScan(Context c) {
        scanScreen = Ui.column(c);
        GradientDrawable bg = new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[]{0xFF080D14, 0xFF030508});
        scanScreen.setBackground(bg);
        scanScreen.setPadding(Ui.dp(c, 120), Ui.dp(c, 90), Ui.dp(c, 120), Ui.dp(c, 60));
        scanTitle = Ui.text(c, 40, Ui.TEXT, Ui.BOLD);
        scanScreen.addView(scanTitle);
        scanDetail = Ui.text(c, 19, Ui.TEXT_2, Ui.REGULAR);
        scanScreen.addView(scanDetail, Ui.margins(c, 0, 14, 0, 0));
        scanProgress = new ProgressBar(c, null, android.R.attr.progressBarStyleHorizontal);
        scanProgress.setProgressTintList(android.content.res.ColorStateList.valueOf(Ui.ACCENT));
        LinearLayout.LayoutParams pp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(c, 8));
        pp.setMargins(0, Ui.dp(c, 28), 0, 0);
        scanScreen.addView(scanProgress, pp);
        scanCount = Ui.text(c, 22, Ui.TEXT, Ui.MEDIUM);
        scanScreen.addView(scanCount, Ui.margins(c, 0, 26, 0, 18));
        scanFound = Ui.column(c);
        scanScreen.addView(scanFound, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        scanHint = Ui.text(c, 15, Ui.TEXT_3, Ui.REGULAR);
        scanScreen.addView(scanHint);
        scanScreen.setVisibility(View.GONE);
        root.addView(scanScreen, frame(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.NO_GRAVITY));
    }
}
