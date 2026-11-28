package com.arkan.ptt;

import android.Manifest;
import android.app.Activity;
import android.content.*;
import android.content.pm.PackageManager;
import android.media.*;
import android.net.wifi.p2p.*;
import android.os.*;
import android.webkit.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

public class MainActivity extends Activity {
    private WebView web;
    private WifiP2pManager manager;
    private WifiP2pManager.Channel channel;
    private BroadcastReceiver receiver;
    private final IntentFilter filter = new IntentFilter();
    private final ArrayList<WifiP2pDevice> peers = new ArrayList<>();
    private volatile boolean audioRunning=false;
    private DatagramSocket audioSocket;
    private Thread captureThread, receiveThread;
    private AudioRecord recorder;
    private AudioTrack player;
    private InetAddress groupOwner;
    private boolean isOwner=false;
    private final CopyOnWriteArrayList<InetSocketAddress> clients = new CopyOnWriteArrayList<>();
    private static final int PORT=8988, SAMPLE_RATE=16000, FRAME=640;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        web=new WebView(this);
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setDomStorageEnabled(true);
        web.addJavascriptInterface(new Bridge(),"AndroidPTT");
        setContentView(web);
        web.loadUrl("file:///android_asset/index.html");
        manager=(WifiP2pManager)getSystemService(WIFI_P2P_SERVICE);
        channel=manager.initialize(this,getMainLooper(),null);
        filter.addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION);
        filter.addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION);
        filter.addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION);
        filter.addAction(WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION);
        receiver=new BroadcastReceiver(){ public void onReceive(Context c,Intent i){
            String a=i.getAction();
            if(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION.equals(a)) loadPeers();
            if(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION.equals(a)) {
                manager.requestConnectionInfo(channel, info -> {
                    if(info!=null && info.groupFormed) {
                        isOwner=info.isGroupOwner;
                        try { groupOwner=InetAddress.getByName(info.groupOwnerAddress.getHostAddress()); startNetwork(); setStatus("متصل مباشرة عبر Wi-Fi Direct"); }
                        catch(Exception e){setStatus("تعذر فتح الاتصال الصوتي");}
                    } else { stopNetwork(); setStatus("غير متصل"); }
                });
            }
        }};
    }
    @Override protected void onResume(){super.onResume();registerReceiver(receiver,filter);}
    @Override protected void onPause(){try{unregisterReceiver(receiver);}catch(Exception ignored){} super.onPause();}
    @Override public void onRequestPermissionsResult(int r,String[] p,int[] g){super.onRequestPermissionsResult(r,p,g); if(r==7){boolean ok=true;for(int x:g)if(x!=PackageManager.PERMISSION_GRANTED)ok=false;if(ok)discover();else setStatus("يلزم السماح بالصلاحيات للاتصال والمايكروفون");}}
    private boolean has(String p){return checkSelfPermission(p)==PackageManager.PERMISSION_GRANTED;}
    private void ask(){
        ArrayList<String> need=new ArrayList<>();
        if(!has(Manifest.permission.RECORD_AUDIO))need.add(Manifest.permission.RECORD_AUDIO);
        if(Build.VERSION.SDK_INT>=33 && !has(Manifest.permission.NEARBY_WIFI_DEVICES))need.add(Manifest.permission.NEARBY_WIFI_DEVICES);
        if(Build.VERSION.SDK_INT<33 && Build.VERSION.SDK_INT>=23 && !has(Manifest.permission.ACCESS_FINE_LOCATION))need.add(Manifest.permission.ACCESS_FINE_LOCATION);
        if(!need.isEmpty())requestPermissions(need.toArray(new String[0]),7); else discover();
    }
    private void loadPeers(){ if(manager==null)return; manager.requestPeers(channel,list->{peers.clear();peers.addAll(list.getDeviceList()); sendPeers();});}
    private void discover(){
        if(manager==null){setStatus("هذا الهاتف لا يدعم Wi-Fi Direct");return;}
        try {manager.discoverPeers(channel,new WifiP2pManager.ActionListener(){
            public void onSuccess(){setStatus("جارٍ البحث عن الهواتف القريبة…");}
            public void onFailure(int reason){setStatus("فشل البحث. تحقق من تشغيل Wi-Fi والصلاحيات");}
        });}catch(SecurityException e){setStatus("يرجى السماح بصلاحية الأجهزة القريبة");}
    }
    private void connect(int index){
        if(index<0||index>=peers.size())return;
        WifiP2pConfig cfg=new WifiP2pConfig(); cfg.deviceAddress=peers.get(index).deviceAddress;
        try{manager.connect(channel,cfg,new WifiP2pManager.ActionListener(){
            public void onSuccess(){setStatus("تم إرسال طلب الاقتران… وافق على الهاتف الآخر إذا طُلب");}
            public void onFailure(int reason){setStatus("تعذر الاقتران. أعد البحث وحاول مجدداً");}
        });}catch(SecurityException e){setStatus("الصلاحيات غير مكتملة");}
    }
    private void sendPeers(){
        StringBuilder b=new StringBuilder("[");
        for(int i=0;i<peers.size();i++){WifiP2pDevice d=peers.get(i);if(i>0)b.append(",");
            b.append("{\"name\":\"").append(js(d.deviceName)).append("\",\"status\":\"")
             .append(d.status==WifiP2pDevice.AVAILABLE?"متاح":"قريب").append("\"}");}
        b.append("]"); runJs("renderPeers("+b+")");
    }
    private String js(String s){return s==null?"هاتف":s.replace("\\","\\\\").replace("\"","\\\"");}
    private void runJs(String s){runOnUiThread(()->{if(web!=null)web.evaluateJavascript(s,null);});}
    private void setStatus(String s){runJs("setAppStatus('"+js(s)+"')");}

    private synchronized void startNetwork(){
        if(audioSocket!=null&&!audioSocket.isClosed())return;
        try{
            audioSocket=isOwner?new DatagramSocket(PORT):new DatagramSocket();
            audioSocket.setSoTimeout(500);
            receiveThread=new Thread(()->{
                byte[] buf=new byte[1500];
                while(audioSocket!=null&&!audioSocket.isClosed()){
                    try{
                        DatagramPacket p=new DatagramPacket(buf,buf.length);audioSocket.receive(p);
                        if(isOwner){
                            InetSocketAddress src=new InetSocketAddress(p.getAddress(),p.getPort());
                            if(!clients.contains(src))clients.add(src);
                            for(InetSocketAddress dst:clients)if(!dst.equals(src))audioSocket.send(new DatagramPacket(p.getData(),p.getLength(),dst));
                        }
                        if(audioRunning && player!=null)player.write(p.getData(),0,p.getLength());
                    }catch(SocketTimeoutException ignored){}catch(Exception e){if(audioSocket!=null&&!audioSocket.isClosed())setStatus("انقطع مسار الصوت");}
                }
            },"PTT-UDP-RX");receiveThread.start();
        }catch(Exception e){setStatus("تعذر إنشاء قناة الصوت");}
    }
    private synchronized void startTalk(){
        if(audioSocket==null||audioSocket.isClosed()){setStatus("اربط هاتفاً أولاً");return;}
        if(audioRunning)return;
        if(!has(Manifest.permission.RECORD_AUDIO)){ask();return;}
        try{
            int min=AudioRecord.getMinBufferSize(SAMPLE_RATE,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT);
            recorder=new AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION,SAMPLE_RATE,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT,Math.max(min,FRAME*4));
            int out=AudioTrack.getMinBufferSize(SAMPLE_RATE,AudioFormat.CHANNEL_OUT_MONO,AudioFormat.ENCODING_PCM_16BIT);
            player=new AudioTrack.Builder().setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()).setAudioFormat(new AudioFormat.Builder().setSampleRate(SAMPLE_RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()).setBufferSizeInBytes(Math.max(out,FRAME*4)).setTransferMode(AudioTrack.MODE_STREAM).build();
            recorder.startRecording();player.play();audioRunning=true;
            captureThread=new Thread(()->{byte[] data=new byte[FRAME];while(audioRunning){int n=recorder.read(data,0,data.length);if(n>0)try{
                DatagramPacket packet=new DatagramPacket(data,n,isOwner?InetAddress.getLoopbackAddress():groupOwner,isOwner?PORT:PORT);
                if(isOwner){for(InetSocketAddress dst:clients)audioSocket.send(new DatagramPacket(data,n,dst));}
                else audioSocket.send(packet);
            }catch(Exception ignored){}}},"PTT-AUDIO-TX");captureThread.start();
            setStatus("أنت تتحدث — إرسال صوت محلي مباشر");
        }catch(Exception e){audioRunning=false;setStatus("تعذر تشغيل الميكروفون");}
    }
    private synchronized void stopTalk(){audioRunning=false;try{if(recorder!=null){recorder.stop();recorder.release();}}catch(Exception ignored){}recorder=null;try{if(player!=null){player.stop();player.release();}}catch(Exception ignored){}player=null;setStatus("متصل — اضغط للتحدث");}
    private synchronized void stopNetwork(){stopTalk();if(audioSocket!=null){audioSocket.close();audioSocket=null;}clients.clear();}
    @Override protected void onDestroy(){stopNetwork();super.onDestroy();}

    public class Bridge{
        @JavascriptInterface public void discover(){runOnUiThread(()->ask());}
        @JavascriptInterface public void connect(int i){runOnUiThread(()->MainActivity.this.connect(i));}
        @JavascriptInterface public void startTalk(){runOnUiThread(()->MainActivity.this.startTalk());}
        @JavascriptInterface public void stopTalk(){runOnUiThread(()->MainActivity.this.stopTalk());}
        @JavascriptInterface public boolean isConnected(){return audioSocket!=null&&!audioSocket.isClosed();}
    }
}