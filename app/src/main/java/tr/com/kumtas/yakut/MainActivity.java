package tr.com.kumtas.yakut;
import android.Manifest;
import android.app.Activity;
import android.os.Bundle;
import android.content.pm.PackageManager;
import android.widget.*;
import android.view.*;
import android.media.*;
import android.media.audiofx.AcousticEchoCanceler;
import com.k2fsa.sherpa.onnx.*;
public class MainActivity extends Activity {
 private volatile int active=-1;
 private int waiting=-1, requested=-1;
 private volatile boolean foreground=true;
 private final android.os.Handler handler=new android.os.Handler(android.os.Looper.getMainLooper());
 private final java.util.concurrent.ExecutorService speechWorker=java.util.concurrent.Executors.newSingleThreadExecutor();
 private OnlineRecognizer engine;
 private final YakutVoiceEngine voice=new YakutVoiceEngine();
 private TextView status, body, pageTitle;
 private int sequence=0;
 private final String[] pages={"Ana Sayfa","Kurumsal","Kentsel Dönüşüm","Hizmetlerimiz","Bölgelerimiz","Projelerimiz","İmar Planları","Malzemeler","İletişim","Ücretsiz Keşif"};
 private void sendSpeech(int id,String type,String value,boolean fin){handler.post(()->{if(requested!=id)return;if(type.equals("start"))status.setText("Dinliyorum");else if(type.equals("error"))status.setText("Mikrofon hatası");else if(type.equals("result")){status.setText(value);if(fin){String n=norm(value);if(n.equals("dur")||n.equals("sus")){voice.pause();status.setText("Duraklatıldı");return;}if(n.equals("devam et")){voice.resume();status.setText("Devam ediyor");return;}for(String p:pages)if(n.equals(norm(p))||n.equals(norm(p)+" sayfasini ac")){showPage(p);break;}}}});}
    private String norm(String s){return java.text.Normalizer.normalize(s.toLowerCase(new java.util.Locale("tr","TR")),java.text.Normalizer.Form.NFD).replaceAll("\\p{M}","").replace('ı','i').replaceAll("[^a-z0-9 ]"," ").trim();}
    private void startNative(int id) {
        if (!foreground) { sendSpeech(id,"end","",false); return; }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            waiting=id;
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO},101);
            return;
        }
        active=id;
        speechWorker.execute(() -> {
            AudioRecord mic=null;
            AcousticEchoCanceler aec=null;
            android.media.audiofx.NoiseSuppressor ns=null;
            OnlineStream stream=null;
            try {
                if (active!=id || !foreground) return;
                if (engine==null) {
                    OnlineRecognizerConfig cfg=new OnlineRecognizerConfig();
                    OnlineModelConfig model=cfg.getModelConfig();
                    model.getTransducer().setEncoder("seda/encoder.int8.onnx");
                    model.getTransducer().setDecoder("seda/decoder.onnx");
                    model.getTransducer().setJoiner("seda/joiner.int8.onnx");
                    model.setTokens("seda/tokens.txt");
                    model.setNumThreads(4);
                    cfg.getEndpointConfig().getRule2().setMinTrailingSilence(0.30f);
                    cfg.setDecodingMethod("modified_beam_search");
                    cfg.setMaxActivePaths(4);
                    try(java.io.InputStream hot=getAssets().open("seda/hotwords.txt")){
                        if(hot.read()!=-1){
                            cfg.setHotwordsFile("seda/hotwords.txt");
                            cfg.setHotwordsScore(1.5f);
                        }
                    }catch(java.io.IOException ignored){}
                    engine=new OnlineRecognizer(getAssets(),cfg);
                }
                int min=AudioRecord.getMinBufferSize(16000,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT);
                mic=new AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION,16000,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT,Math.max(min,6400));
                if (AcousticEchoCanceler.isAvailable()) {
                    aec=AcousticEchoCanceler.create(mic.getAudioSessionId());
                    if(aec!=null) aec.setEnabled(true);
                }
                if(android.media.audiofx.NoiseSuppressor.isAvailable()) {
                    ns=android.media.audiofx.NoiseSuppressor.create(mic.getAudioSessionId());
                    if(ns!=null)ns.setEnabled(true);
                }
                stream=engine.createStream("");
                if(mic.getState()!=AudioRecord.STATE_INITIALIZED)throw new IllegalStateException("microphone init");
                mic.startRecording();
                if(mic.getRecordingState()!=AudioRecord.RECORDSTATE_RECORDING)throw new IllegalStateException("microphone start");
                sendSpeech(id,"start","",false);
                short[] pcm=new short[320];
                String last="";
                long lastChange=android.os.SystemClock.elapsedRealtime();
                while(active==id && foreground) {
                    int n=mic.read(pcm,0,pcm.length);
                    if(n<=0) throw new IllegalStateException("microphone read");
                    float[] samples=new float[n];
                    for(int i=0;i<n;i++) samples[i]=pcm[i]/32768f;
                    stream.acceptWaveform(samples,16000);
                    while(engine.isReady(stream)) engine.decode(stream);
                    String value=engine.getResult(stream).getText().trim();
                    long now=android.os.SystemClock.elapsedRealtime();
                    if(!value.equals(last))lastChange=now;
                    boolean endpoint=engine.isEndpoint(stream)||(!value.isEmpty() && now-lastChange>750);
                    if(!value.isEmpty() && (!value.equals(last)||endpoint)) {
                        if(last.isEmpty()) sendSpeech(id,"speechstart","",false);
                        if(endpoint) android.util.Log.i("YakutSpeech","Final: "+value);
                        String normalized=norm(value).replaceAll(" +"," ");
                        java.util.regex.Matcher control=java.util.regex.Pattern.compile("(?:^|\\s)(sus+|suz|dur+|devam ?et|devam edin|de vam et)(?:\\s+lutfen)?$").matcher(normalized);
                        if(control.find()) {
                            String command=control.group(1).startsWith("dur")?"dur":(control.group(1).startsWith("sus")||control.group(1).equals("suz"))?"sus":"devam et";
                            sendSpeech(id,"result",command,true);
                            sendSpeech(id,"speechend","",false);
                            android.util.Log.i("YakutSpeech","Priority control: "+control.group(1));
                            engine.reset(stream);
                            last="";
                            lastChange=now;
                            continue;
                        }
                        sendSpeech(id,"result",value,endpoint);
                        last=value;
                    }
                    if(endpoint) {
                        if(!last.isEmpty()) sendSpeech(id,"speechend","",false);
                        engine.reset(stream); last="";
                    }
                }
            } catch(Throwable e) {
                android.util.Log.e("YakutSpeech","Native recognition failed",e);
                sendSpeech(id,"error","audio-capture",false);
            } finally {
                if(mic!=null){try{mic.stop();}catch(Exception ignored){} mic.release();}
                if(aec!=null)aec.release();
                if(ns!=null)ns.release();
                if(stream!=null)stream.release();
                sendSpeech(id,"end","",false);
            }
        });
    }


 private int dp(int x){return (int)(x*getResources().getDisplayMetrics().density+0.5f);}
 private TextView label(String s,int size){TextView t=new TextView(this);t.setText(s);t.setTextSize(size);t.setTextColor(0xff16477e);t.setPadding(dp(12),dp(8),dp(12),dp(8));return t;}
 private void showPage(String p){pageTitle.setText(p);body.setText(p.equals("Ana Sayfa")?"Güvenle yükselen yaşam alanları":p.equals("Kurumsal")?"Kumtaş İnşaat • 2004":"Bu bölümün yerel içeriği hazırlanıyor.");}
 private void listen(){if(checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED){requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO},101);return;}if(active!=-1)return;requested=++sequence;startNative(requested);}
 @Override public void onCreate(Bundle b){super.onCreate(b);getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);setVolumeControlStream(AudioManager.STREAM_MUSIC);
 LinearLayout root=new LinearLayout(this);root.setOrientation(1);root.setBackgroundColor(0xffffffff);
 ImageView logo=new ImageView(this);logo.setImageResource(R.drawable.kumtas);logo.setScaleType(ImageView.ScaleType.FIT_CENTER);root.addView(logo,new LinearLayout.LayoutParams(-1,dp(80)));
 TextView banner=label("KUMTAŞ İNŞAAT",24);banner.setGravity(Gravity.CENTER);banner.setTypeface(null,1);root.addView(banner);
 Spinner menu=new Spinner(this);ArrayAdapter<String> adapter=new ArrayAdapter<>(this,android.R.layout.simple_spinner_dropdown_item,pages);menu.setAdapter(adapter);root.addView(menu,new LinearLayout.LayoutParams(-1,dp(52)));
 ScrollView scroll=new ScrollView(this);LinearLayout section=new LinearLayout(this);section.setOrientation(1);pageTitle=label("",24);body=label("",18);section.addView(pageTitle);section.addView(body);scroll.addView(section);root.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
 TextView yakut=label("YAKUT • Dijital Asistan",20);yakut.setGravity(Gravity.CENTER);root.addView(yakut);status=label("Ses motoru hazırlanıyor",16);status.setGravity(Gravity.CENTER);root.addView(status);
 menu.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener(){public void onItemSelected(AdapterView<?> a,View v,int i,long l){showPage(pages[i]);}public void onNothingSelected(AdapterView<?> a){}});
 setContentView(root);showPage(pages[0]);listen();}
 @Override public void onRequestPermissionsResult(int c,String[] p,int[] g){super.onRequestPermissionsResult(c,p,g);if(c==101&&g.length>0&&g[0]==PackageManager.PERMISSION_GRANTED)listen();else status.setText("Mikrofon izni gerekli");}
 @Override protected void onPause(){foreground=false;active=-1;requested=-1;super.onPause();}
 @Override protected void onResume(){super.onResume();foreground=true;if(status!=null&&checkSelfPermission(Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED)listen();}
 @Override protected void onDestroy(){foreground=false;active=-1;requested=-1;speechWorker.execute(()->{if(engine!=null)engine.release();});speechWorker.shutdown();voice.close();super.onDestroy();}
}
