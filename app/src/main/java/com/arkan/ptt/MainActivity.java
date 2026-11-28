package com.arkan.ptt;

import android.Manifest;
import android.app.Activity;
import android.content.*;
import android.content.pm.PackageManager;
import android.media.*;
import android.net.*;
import android.net.wifi.p2p.*;
import android.os.*;
import android.webkit.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

public class MainActivity extends Activity {
    private WebView web;
    private WifiP2pManager manager;
    private ConnectivityManager connectivity;
    private Network p2pNetwork;
    private AudioManager audioManager;
    private WifiP2pManager.Channel channel;
    private BroadcastReceiver receiver;
    private final IntentFilter filter = new IntentFilter();
    private final ArrayList<WifiP2pDevice> peers = new ArrayList<>();
    private volatile boolean talking = false;
    private volatile boolean peerReady = false;
    private volatile DatagramSocket audioSocket;
    private Thread captureThread, receiveThread;
    private AudioRecord recorder;
    private AudioTrack player;
    private InetAddress groupOwner;
    private boolean isOwner = false;
    private final CopyOnWriteArrayList<InetSocketAddress> clients = new CopyOnWriteArrayList<>();
    private static final int PORT = 8988, SAMPLE_RATE = 16000, FRAME = 640;
    private static final byte[] JOIN = new byte[]{'J','O','I','N'};
    private static final byte[] ACK = new byte[]{'A','C','K','!'};
    private volatile long joinSentCount = 0, joinReceivedCount = 0, ackReceivedCount = 0;
    private volatile String p2pInterfaceName = "غير معروف";

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        web = new WebView(this);
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setDomStorageEnabled(true);
        web.addJavascriptInterface(new Bridge(), "AndroidPTT");
        setContentView(web);
        web.loadUrl("file:///android_asset/index.html");
        manager = (WifiP2pManager)getSystemService(WIFI_P2P_SERVICE);
        connectivity = (ConnectivityManager)getSystemService(CONNECTIVITY_SERVICE);
        audioManager = (AudioManager)getSystemService(AUDIO_SERVICE);
        channel = manager.initialize(this, getMainLooper(), null);
        filter.addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION);
        filter.addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION);
        filter.addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION);
        filter.addAction(WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION);
        receiver = new BroadcastReceiver() {
            public void onReceive(Context c, Intent i) {
                String a = i.getAction();
                if (WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION.equals(a)) loadPeers();
                if (WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION.equals(a)) {
                    manager.requestConnectionInfo(channel, info -> {
                        if (info != null && info.groupFormed) {
                            isOwner = info.isGroupOwner;
                            try {
                                groupOwner = InetAddress.getByName(info.groupOwnerAddress.getHostAddress());
                                runJs("setConnectionState(false)");
                                setStatus("اتصال الهاتفين قائم — جارٍ تجهيز شبكة الصوت...");
                                startNetworkWithRetry(0);
                            } catch (Exception e) { setStatus("تعذر تشغيل قناة الصوت"); }
                        } else {
                            stopNetwork();
                            setStatus("غير متصل");
                            runJs("setConnectionState(false)");
                        }
                    });
                }
            }
        };
    }

    @Override protected void onResume() { super.onResume(); registerReceiver(receiver, filter); }
    @Override protected void onPause() { try { unregisterReceiver(receiver); } catch (Exception ignored) {} super.onPause(); }

    @Override public void onRequestPermissionsResult(int r, String[] p, int[] g) {
        super.onRequestPermissionsResult(r, p, g);
        if (r == 7 || r == 8) {
            boolean ok = true;
            for (int x : g) if (x != PackageManager.PERMISSION_GRANTED) ok = false;
            if (ok) { if (r == 8) createHostGroup(); else discover(); }
            else setStatus("يلزم السماح بصلاحية الميكروفون والأجهزة القريبة");
        }
    }

    private boolean has(String p) { return checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED; }
    private void ask() {
        ArrayList<String> need = new ArrayList<>();
        if (!has(Manifest.permission.RECORD_AUDIO)) need.add(Manifest.permission.RECORD_AUDIO);
        if (Build.VERSION.SDK_INT >= 33 && !has(Manifest.permission.NEARBY_WIFI_DEVICES)) need.add(Manifest.permission.NEARBY_WIFI_DEVICES);
        if (Build.VERSION.SDK_INT < 33 && Build.VERSION.SDK_INT >= 23 && !has(Manifest.permission.ACCESS_FINE_LOCATION)) need.add(Manifest.permission.ACCESS_FINE_LOCATION);
        if (!need.isEmpty()) requestPermissions(need.toArray(new String[0]), 7); else discover();
    }


    private void host() {
        ArrayList<String> need = new ArrayList<>();
        if (!has(Manifest.permission.RECORD_AUDIO)) need.add(Manifest.permission.RECORD_AUDIO);
        if (Build.VERSION.SDK_INT >= 33 && !has(Manifest.permission.NEARBY_WIFI_DEVICES)) need.add(Manifest.permission.NEARBY_WIFI_DEVICES);
        if (Build.VERSION.SDK_INT < 33 && Build.VERSION.SDK_INT >= 23 && !has(Manifest.permission.ACCESS_FINE_LOCATION)) need.add(Manifest.permission.ACCESS_FINE_LOCATION);
        if (!need.isEmpty()) { requestPermissions(need.toArray(new String[0]), 8); return; }
        createHostGroup();
    }

    private void createHostGroup() {
        if (manager == null) { setStatus("هذا الهاتف لا يدعم Wi-Fi Direct"); return; }
        setStatus("جارٍ تنظيف اتصال Wi-Fi Direct السابق...");
        // Clear any stale P2P group left by an earlier attempt before creating a new host group.
        try {
            manager.removeGroup(channel, new WifiP2pManager.ActionListener() {
                public void onSuccess() {
                    new Handler(getMainLooper()).postDelayed(() -> createHostGroupAttempt(0), 900);
                }
                public void onFailure(int reason) {
                    // No existing group is normal; BUSY may mean the framework needs a short pause.
                    new Handler(getMainLooper()).postDelayed(() -> createHostGroupAttempt(0), reason == WifiP2pManager.BUSY ? 1400 : 500);
                }
            });
        } catch (SecurityException e) {
            setStatus("اسمح بصلاحية الأجهزة القريبة أولاً");
        }
    }

    private void createHostGroupAttempt(int attempt) {
        try {
            manager.createGroup(channel, new WifiP2pManager.ActionListener() {
                public void onSuccess() {
                    setStatus("هذا الهاتف جاهز لاستقبال اتصال صديق — اترك التطبيق مفتوحاً");
                    runJs("setHostMode(true)");
                }
                public void onFailure(int reason) {
                    if (reason == WifiP2pManager.BUSY && attempt < 2) {
                        setStatus("نظام Wi-Fi Direct مشغول — إعادة المحاولة تلقائياً...");
                        new Handler(getMainLooper()).postDelayed(() -> createHostGroupAttempt(attempt + 1), 1400);
                    } else {
                        String detail = reason == WifiP2pManager.BUSY ? "النظام مشغول بعد تنظيف الاتصال القديم" :
                            reason == WifiP2pManager.P2P_UNSUPPORTED ? "الجهاز لا يدعم Wi-Fi Direct" : "خطأ داخلي";
                        setStatus("تعذر فتح وضع استقبال الاتصال: " + detail + " (رمز " + reason + ")");
                    }
                }
            });
        } catch (SecurityException e) {
            setStatus("اسمح بصلاحية الأجهزة القريبة أولاً");
        }
    }

    private void loadPeers() {
        if (manager == null) return;
        manager.requestPeers(channel, list -> { peers.clear(); peers.addAll(list.getDeviceList()); sendPeers(); });
    }

    private void discover() {
        if (manager == null) { setStatus("هذا الهاتف لا يدعم Wi-Fi Direct"); return; }
        try {
            manager.discoverPeers(channel, new WifiP2pManager.ActionListener() {
                public void onSuccess() { setStatus("جارٍ البحث عن الهواتف القريبة…"); }
                public void onFailure(int reason) { setStatus("فشل البحث. تحقق من تشغيل Wi-Fi والصلاحيات"); }
            });
        } catch (SecurityException e) { setStatus("يرجى السماح بصلاحية الأجهزة القريبة"); }
    }

    private void connect(int index) {
        if (index < 0 || index >= peers.size()) {
            setStatus("لم يعد الهاتف في قائمة الأجهزة القريبة. أعد البحث");
            runJs("resetPeerButtons()");
            return;
        }
        WifiP2pConfig cfg = new WifiP2pConfig();
        cfg.deviceAddress = peers.get(index).deviceAddress;
        runJs("setPeerButton(" + index + ",'جارٍ إرسال طلب الاتصال…',true)");
        setStatus("جارٍ طلب الاتصال بالهاتف المحدد…");
        try {
            manager.connect(channel, cfg, new WifiP2pManager.ActionListener() {
                public void onSuccess() {
                    setStatus("تم إرسال طلب الاتصال — انتظر قبول الهاتف الآخر");
                    runJs("setPeerButton(" + index + ",'بانتظار القبول…',true)");
                }
                public void onFailure(int reason) {
                    setStatus("فشل طلب الاتصال (رمز " + reason + ") — أعد المحاولة");
                    runJs("setPeerButton(" + index + ",'إعادة الاتصال',false)");
                }
            });
        } catch (SecurityException e) {
            setStatus("الصلاحيات غير مكتملة — اسمح للأجهزة القريبة");
            runJs("setPeerButton(" + index + ",'إعادة الاتصال',false)");
        }
    }

    private void sendPeers() {
        StringBuilder b = new StringBuilder("[");
        for (int i=0; i<peers.size(); i++) {
            WifiP2pDevice d = peers.get(i);
            if (i>0) b.append(",");
            b.append("{\"name\":\"").append(js(d.deviceName)).append("\",\"status\":\"")
             .append(d.status == WifiP2pDevice.AVAILABLE ? "متاح" : "قريب").append("\"}");
        }
        b.append("]");
        runJs("renderPeers(" + b + ")");
    }

    private String js(String s) { return s == null ? "هاتف" : s.replace("\\","\\\\").replace("'","\\'").replace("\"","\\\""); }
    private void runJs(String s) { runOnUiThread(() -> { if (web != null) web.evaluateJavascript(s, null); }); }
    private void setStatus(String s) { runJs("setAppStatus('" + js(s) + "')"); }

    private Network findP2pNetwork() {
        if (connectivity == null || groupOwner == null) return null;
        // Never fall back to the phone's ordinary Wi-Fi/mobile network. PTT packets
        // must travel over the dedicated Wi-Fi Direct P2P interface.
        for (Network n : connectivity.getAllNetworks()) {
            LinkProperties lp = connectivity.getLinkProperties(n);
            if (lp == null) continue;
            String iface = lp.getInterfaceName();
            if (iface == null || !iface.toLowerCase(Locale.US).contains("p2p")) continue;
            for (RouteInfo route : lp.getRoutes()) {
                if (route.matches(groupOwner)) return n;
            }
        }
        return null;
    }

    private void startNetworkWithRetry(final int attempt) {
        if (attempt == 0) setStatus("اتصال الهاتفين قائم — جارٍ تجهيز قناة الصوت...");
        boolean ready = startNetwork();
        if (ready) {
            setStatus(isOwner ? "اتصال Wi-Fi Direct قائم — المضيف ينتظر طلب قناة الصوت" : "اتصال Wi-Fi Direct قائم — جارٍ إرسال طلب قناة الصوت");
            return;
        }
        if (attempt < 15) {
            new Handler(getMainLooper()).postDelayed(() -> startNetworkWithRetry(attempt + 1), 1000);
        } else {
            setStatus("اتصل الهاتفان لكن شبكة الصوت لم تظهر بعد 15 محاولة. أعد تشغيل Wi-Fi في الجهازين ثم أعد الاتصال");
            runJs("setConnectionState(false)");
        }
    }

    private synchronized boolean startNetwork() {
        if (audioSocket != null && !audioSocket.isClosed()) return true;
        peerReady = false;
        try {
            p2pNetwork = findP2pNetwork();
            if (p2pNetwork == null) throw new IllegalStateException("Wi-Fi Direct network route is not available");
            LinkProperties activeLinks = connectivity.getLinkProperties(p2pNetwork);
            p2pInterfaceName = activeLinks != null ? String.valueOf(activeLinks.getInterfaceName()) : "غير معروف";
            DatagramSocket socket = new DatagramSocket(null);
            socket.setReuseAddress(true);
            p2pNetwork.bindSocket(socket);
            socket.bind(new InetSocketAddress(isOwner ? PORT : 0));
            audioSocket = socket;
            joinSentCount = 0;
            joinReceivedCount = 0;
            ackReceivedCount = 0;
            setStatus((isOwner ? "المضيف" : "الهاتف المنضم") + " جهّز منفذ الصوت " + socket.getLocalPort() + " عبر " + p2pInterfaceName);
            audioSocket.setSoTimeout(500);
            if (audioManager != null) {
                audioManager.setMode(AudioManager.MODE_IN_COMMUNICATION);
                audioManager.setSpeakerphoneOn(true);
            }
            int out = AudioTrack.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
            player = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(new AudioFormat.Builder().setSampleRate(SAMPLE_RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setBufferSizeInBytes(Math.max(out, FRAME * 8))
                .setTransferMode(AudioTrack.MODE_STREAM).build();
            player.play();

            receiveThread = new Thread(() -> {
                byte[] buf = new byte[2048];
                while (audioSocket != null && !audioSocket.isClosed()) {
                    try {
                        DatagramPacket packet = new DatagramPacket(buf, buf.length);
                        audioSocket.receive(packet);
                        InetSocketAddress source = new InetSocketAddress(packet.getAddress(), packet.getPort());
                        if (packet.getLength() == ACK.length && packet.getData()[0]=='A' && packet.getData()[1]=='C' && packet.getData()[2]=='K' && packet.getData()[3]=='!') {
                            ackReceivedCount++;
                            peerReady = true;
                            setStatus("وصل تأكيد المضيف ACK — قناة الصوت جاهزة");
                            runJs("setConnectionState(true)");
                            continue;
                        }
                        if (isOwner) {
                            if (packet.getLength() == JOIN.length && packet.getData()[0]=='J' && packet.getData()[1]=='O' && packet.getData()[2]=='I' && packet.getData()[3]=='N') {
                                joinReceivedCount++;
                                if (!clients.contains(source)) clients.add(source);
                                peerReady = true;
                                audioSocket.send(new DatagramPacket(ACK, ACK.length, source));
                                setStatus("وصل طلب JOIN من " + source.getAddress().getHostAddress() + " — أُرسل ACK للموبايل الثاني");

                                runJs("setConnectionState(true)");
                                continue;
                            }
                            if (!clients.contains(source)) clients.add(source);
                            for (InetSocketAddress dst : clients) {
                                if (!dst.equals(source)) audioSocket.send(new DatagramPacket(packet.getData(), packet.getLength(), dst));
                            }
                        }
                        AudioTrack activePlayer = player;
                        if (activePlayer != null && activePlayer.getState() == AudioTrack.STATE_INITIALIZED)
                            activePlayer.write(packet.getData(), packet.getOffset(), packet.getLength());
                    } catch (SocketTimeoutException ignored) {
                    } catch (Exception e) {
                        if (audioSocket != null && !audioSocket.isClosed()) setStatus("خطأ استقبال UDP: " + e.getClass().getSimpleName() + " — " + String.valueOf(e.getMessage()));
                    }
                }
            }, "PTT-UDP-RX");
            receiveThread.start();

            if (!isOwner && groupOwner != null) {
                DatagramSocket joinSocket = audioSocket;
                InetAddress owner = groupOwner;
                Thread joinThread = new Thread(() -> {
                    for (int attempt = 0; attempt < 40 && !peerReady && joinSocket != null && !joinSocket.isClosed(); attempt++) {
                        try {
                            joinSocket.send(new DatagramPacket(JOIN, JOIN.length, owner, PORT));
                            joinSentCount++;
                            if (attempt == 0 || attempt % 5 == 4) {
                                setStatus("الهاتف الثاني يرسل طلب الصوت JOIN رقم " + joinSentCount + " إلى " + owner.getHostAddress() + ":" + PORT + " عبر " + p2pInterfaceName);
                            }
                            Thread.sleep(1000);
                        } catch (Exception ignored) { break; }
                    }
                    if (!peerReady) { setStatus("لم يصل ACK بعد " + joinSentCount + " طلب JOIN. شبكة=" + p2pInterfaceName + "، عنوان المضيف=" + owner.getHostAddress() + ". افحص حالة المضيف"); runJs("setConnectionState(false)"); }
                }, "PTT-JOIN");
                joinThread.start();
            }
            return true;
        } catch (Exception e) {
            stopNetwork();
            setStatus("فشل تشغيل قناة الصوت: " + e.getClass().getSimpleName());
            return false;
        }
    }

    private synchronized void startTalk() {
        if (audioSocket == null || audioSocket.isClosed()) { setStatus("قناة الصوت غير متصلة — أعد الاقتران"); return; }
        if (!peerReady) { setStatus("بانتظار تأكيد الهاتف الآخر لقناة الصوت"); return; }
        if (talking) return;
        if (!has(Manifest.permission.RECORD_AUDIO)) { ask(); return; }
        try {
            int min = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            recorder = new AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(min, FRAME * 8));
            if (recorder.getState() != AudioRecord.STATE_INITIALIZED) throw new IllegalStateException("Microphone unavailable");
            recorder.startRecording();
            talking = true;
            captureThread = new Thread(() -> {
                byte[] data = new byte[FRAME];
                while (talking) {
                    int n = recorder != null ? recorder.read(data, 0, data.length) : -1;
                    if (n > 0) {
                        try {
                            if (isOwner) {
                                for (InetSocketAddress dst : clients)
                                    audioSocket.send(new DatagramPacket(data, n, dst));
                            } else if (groupOwner != null) {
                                audioSocket.send(new DatagramPacket(data, n, groupOwner, PORT));
                            }
                        } catch (Exception ignored) {}
                    }
                }
            }, "PTT-AUDIO-TX");
            captureThread.start();
            setStatus("أنت تتحدث — أرسل صوتك الآن");
        } catch (Exception e) {
            talking = false;
            releaseRecorder();
            setStatus("تعذر تشغيل الميكروفون — تحقق من صلاحية التسجيل");
        }
    }

    private synchronized void releaseRecorder() {
        try { if (recorder != null) { recorder.stop(); recorder.release(); } } catch (Exception ignored) {}
        recorder = null;
    }

    private synchronized void stopTalk() {
        talking = false;
        releaseRecorder();
        if (audioSocket != null && !audioSocket.isClosed()) setStatus("متصل — اضغط للتحدث");
    }

    private synchronized void stopNetwork() {
        talking = false;
        releaseRecorder();
        try { if (player != null) { player.pause(); player.flush(); player.stop(); player.release(); } } catch (Exception ignored) {}
        player = null;
        if (audioSocket != null) { audioSocket.close(); audioSocket = null; }
        clients.clear();
        peerReady = false;
        p2pNetwork = null;
        if (audioManager != null) {
            try { audioManager.setSpeakerphoneOn(false); audioManager.setMode(AudioManager.MODE_NORMAL); } catch (Exception ignored) {}
        }
    }

    @Override protected void onDestroy() { stopNetwork(); super.onDestroy(); }

    public class Bridge {
        @JavascriptInterface public void discover() { runOnUiThread(() -> ask()); }
        @JavascriptInterface public void host() { runOnUiThread(() -> MainActivity.this.host()); }
        @JavascriptInterface public void connect(int i) { runOnUiThread(() -> MainActivity.this.connect(i)); }
        @JavascriptInterface public void startTalk() { runOnUiThread(() -> MainActivity.this.startTalk()); }
        @JavascriptInterface public void stopTalk() { runOnUiThread(() -> MainActivity.this.stopTalk()); }
        @JavascriptInterface public boolean isConnected() { return audioSocket != null && !audioSocket.isClosed() && peerReady; }
    }
}