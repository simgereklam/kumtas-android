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
 private android.speech.tts.TextToSpeech tts;
 private boolean ttsReady;
 private volatile int utterance;
 private void initTts(){
 tts=new android.speech.tts.TextToSpeech(this,result->handler.post(()->{
 if(result!=android.speech.tts.TextToSpeech.SUCCESS||tts==null)return;
 int lang=tts.setLanguage(new java.util.Locale("tr","TR"));
 if(lang<0){status.setText("Türkçe çevrimdışı ses bulunamadı");return;}
 java.util.Set<android.speech.tts.Voice> voices=tts.getVoices();
 if(voices!=null)for(android.speech.tts.Voice v:voices)if(v.getLocale().getLanguage().equals("tr")&&!v.isNetworkConnectionRequired()){tts.setVoice(v);ttsReady=true;break;}
 if(!ttsReady){status.setText("Türkçe çevrimdışı ses bulunamadı");return;}
 tts.setOnUtteranceProgressListener(new android.speech.tts.UtteranceProgressListener(){
 public void onStart(String id){}
 public void onError(String id){handler.post(()->status.setText("Ses üretim hatası"));}
 public void onDone(String id){
 java.io.File file=new java.io.File(getCacheDir(),"yakut-"+id+".wav");
 try(java.io.RandomAccessFile r=new java.io.RandomAccessFile(file,"r")){
 if(r.readInt()!=0x52494646)return;
 r.seek(12);int rate=0,channels=0,bits=0,format=0;
 while(r.getFilePointer()+8<=r.length()){
 byte[] tag=new byte[4];r.readFully(tag);String type=new String(tag,java.nio.charset.StandardCharsets.US_ASCII);
 int size=Integer.reverseBytes(r.readInt());long next=r.getFilePointer()+size+(size&1);
 if(size<0||next>r.length()+1)return;
 if(type.equals("fmt ")){format=Short.reverseBytes(r.readShort())&65535;channels=Short.reverseBytes(r.readShort())&65535;rate=Integer.reverseBytes(r.readInt());r.skipBytes(6);bits=Short.reverseBytes(r.readShort())&65535;}
 if(type.equals("data")&&format==1&&bits==16&&channels==1&&rate>0){float[] pcm=new float[size/2];for(int i=0;i<pcm.length;i++)pcm[i]=Short.reverseBytes(r.readShort())/32768f;final int hz=rate;handler.post(()->{if(id.equals(Integer.toString(utterance)))voice.speak(pcm,hz);});break;}
 r.seek(next);
 }
 }catch(Exception e){android.util.Log.e("YakutVoice","WAV",e);}finally{file.delete();}
 }
 });
 say("Merhaba, ben Yakut. Sizin için ne yapabilirim?");
 }));
 }
 private void say(String text){if(!ttsReady)return;voice.stop();tts.stop();String id=Integer.toString(++utterance);tts.synthesizeToFile(text,new Bundle(),new java.io.File(getCacheDir(),"yakut-"+id+".wav"),id);}
 private OnlineRecognizer engine;
 private CommandEngine commands;
 private final YakutVoiceEngine voice=new YakutVoiceEngine();
 private TextView status, body, pageTitle, diagnostic;
 private int sequence=0;
 private final String[] pages={"Ana Sayfa","Kurumsal","Kentsel Dönüşüm","Hizmetlerimiz","Bölgelerimiz","Projelerimiz","İmar Planları","Malzemeler","İletişim","Ücretsiz Keşif"};
 private void sendSpeech(int id,String type,String value,boolean fin){handler.post(()->{if(requested!=id)return;if(type.equals("end")){if(foreground)handler.postDelayed(()->{if(requested==id&&active==-1&&foreground)listen();},500);}else if(type.equals("start"))status.setText("Dinliyorum");else if(type.equals("error"))status.setText("Mikrofon hatası: "+value);else if(type.equals("result")){status.setText(value);if(fin){String n=norm(value);if(n.equals("dur")||n.equals("sus")){voice.pause();status.setText("Duraklatıldı");return;}if(n.equals("devam et")){voice.resume();status.setText("Devam ediyor");return;}if(voice.isPlaying())return;for(String p:pages)if(n.replace(" ","").equals(norm(p).replace(" ",""))||n.equals(norm(p)+" sayfasini ac")){showPage(p);say(p.equals("Ana Sayfa")?"Ana sayfadayız.":p+" sayfasındayız.");return;} if(n.contains("kentsel donusum")&&(n.contains("nedir")||n.contains("anlat")||n.contains("bilgi")))say("Kentsel dönüşüm, riskli yapıların güvenli ve dayanıklı yapılara dönüştürülmesi sürecidir. Öncelikle mevcut binanın durumu değerlendirilir. Ardından gerekli projeler hazırlanır, resmi izinler alınır ve inşaat süreci başlar. Amaç, insanların daha güvenli ve konforlu yaşam alanlarına kavuşmasıdır.");else if(n.contains("istanbul")&&(n.contains("anlat")||n.contains("bilgi")))say("İstanbul, Avrupa ve Asya kıtalarını birbirine bağlayan tarihi bir şehirdir. Boğazı, tarihi yapıları ve kültürel zenginlikleriyle tanınır. İstanbul, Türkiye’nin önemli ticaret, kültür ve ulaşım merkezlerinden biridir.");else if(n.contains("kendini tanit")||n.contains("sen kimsin"))say("Ben Yakut, Kumtaş İnşaat dijital asistanınızım. Türkçe sesli komutlarınızı dinleyebilir, uygulama içerisinde istediğiniz sayfayı açabilir ve bazı sorularınıza cevap verebilirim. Konuşmamı durdurmak için dur komutunu kullanabilirsiniz.");else if(n.contains("insaat")&&(n.contains("asama")||n.contains("nasil yapilir")))say("İnşaat süreci zemin etüdü ve proje hazırlığıyla başlar. Ardından temel, taşıyıcı sistem, duvarlar ve tesisatlar yapılır. Son aşamada yalıtım, iç mekan uygulamaları ve gerekli kontroller tamamlanır.");else if(n.contains("nasilsin")||n.contains("naber"))say("İyiyim, teşekkür ederim. Siz nasılsınız?");else if(n.contains("merhaba")||n.equals("selam"))say("Merhaba, size nasıl yardımcı olabilirim?");else if(n.contains("tesekkur"))say("Rica ederim.");else if(n.equals("yakut"))say("Sizi dinliyorum.");else if(n.contains("sayfa hakkinda bilgi"))say(body.getText().toString());}}});}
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
                    cfg.getEndpointConfig().getRule2().setMinTrailingSilence(0.60f);
                    cfg.setDecodingMethod("modified_beam_search");
                    cfg.setMaxActivePaths(4);
                    try(java.io.InputStream hot=getAssets().open("seda/hotwords.txt")){
                        if(hot.read()!=-1){
                            cfg.setHotwordsFile("seda/hotwords.txt");
                            cfg.setHotwordsScore(2.5f);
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
                if(false && android.media.audiofx.NoiseSuppressor.isAvailable()) {
                    ns=android.media.audiofx.NoiseSuppressor.create(mic.getAudioSessionId());
                    if(ns!=null)ns.setEnabled(true);
                }
                stream=engine.createStream("");
                if(mic.getState()!=AudioRecord.STATE_INITIALIZED)throw new IllegalStateException("microphone init");
                mic.startRecording();
                handler.post(()->{AudioManager audio=(AudioManager)getSystemService(AUDIO_SERVICE);audio.setSpeakerphoneOn(true);audio.setStreamVolume(AudioManager.STREAM_VOICE_CALL,audio.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL),0);});
                if(mic.getRecordingState()!=AudioRecord.RECORDSTATE_RECORDING)throw new IllegalStateException("microphone start");
                sendSpeech(id,"start","",false);
                short[] pcm=new short[320]; long meterAt=0; float meterPeak=0; float gain=3.5f;
                String last="";
                long lastChange=android.os.SystemClock.elapsedRealtime();
                while(active==id && foreground) {
                    int n=mic.read(pcm,0,pcm.length);
                    if(n<=0) throw new IllegalStateException("microphone read");
                    double energy=0;for(int i=0;i<n;i++)energy+=(double)pcm[i]*pcm[i];double rms=Math.sqrt(energy/n)/32768.0;
                    float target=(float)Math.max(1.0,Math.min(8.0,0.12/Math.max(0.008,rms)));
                    gain+= (target-gain)*(target<gain?0.35f:0.12f);
                    short[] enhanced=new short[n];for(int i=0;i<n;i++)enhanced[i]=(short)Math.max(-32768,Math.min(32767,pcm[i]*gain));
                    String local=commands.feed(enhanced,n);
                    if(local!=null){if(local.startsWith("trained:")){handler.post(()->diagnostic.setText("Kaydedildi: "+local.substring(8)));}else{sendSpeech(id,"result",local,true);}engine.reset(stream);last="";continue;}
                    if(commands.training!=null){engine.reset(stream);last="";continue;}
                    float[] samples=new float[n];
                    for(int i=0;i<n;i++) samples[i]=Math.max(-1f,Math.min(1f,enhanced[i]/32768f));
                    for(float sample:samples)meterPeak=Math.max(meterPeak,Math.abs(sample)); long meterNow=android.os.SystemClock.elapsedRealtime(); if(meterNow-meterAt>1000){meterAt=meterNow;final int level=(int)(meterPeak*100);meterPeak=0;handler.post(()->{if(requested==id && !voice.isPlaying())status.setText("Dinliyorum • Mikrofon: %"+level);});} stream.acceptWaveform(samples,16000);
                    while(engine.isReady(stream)) engine.decode(stream);
                    String value=engine.getResult(stream).getText().trim();
                    long now=android.os.SystemClock.elapsedRealtime();
                    if(!value.equals(last))lastChange=now;
                    boolean endpoint=engine.isEndpoint(stream);
                    if(!value.isEmpty() && (!value.equals(last)||endpoint)) {
                        if(last.isEmpty()) sendSpeech(id,"speechstart","",false);
                        if(endpoint) android.util.Log.i("YakutSpeech","Final: "+value);
                        final String heard=value; final boolean playing=voice.isPlaying(); handler.post(()->{if(requested==id && diagnostic!=null)diagnostic.setText((playing?"Konuşurken algılanan: ":"Algılanan: ")+heard);});
                        String normalized=norm(value).replaceAll(" +"," ");
                        if(voice.isPlaying()){if(normalized.equals("rus")||normalized.equals("yakut rus"))normalized="sus";else if(normalized.equals("gor")||normalized.equals("yakut gor"))normalized="dur";}
                        java.util.regex.Matcher control=java.util.regex.Pattern.compile("(?:^|\\s)(sus+|suz|susunuz|dur+|durr|durun|devam ?et|devam edin|de vam et)(?:\\s+lutfen)?$").matcher(normalized);
                        if(control.find()) {
                            android.util.Log.i("YakutSpeech","Control while playback="+voice.isPlaying()+" raw="+value);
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
                sendSpeech(id,"error",e.toString(),false);
            } finally {
                if(mic!=null){try{mic.stop();}catch(Exception ignored){} mic.release();}
                if(aec!=null)aec.release();
                if(ns!=null)ns.release();
                if(stream!=null)stream.release();
                if(active==id)active=-1;
                sendSpeech(id,"end","",false);
            }
        });
    }


 private int dp(int x){return (int)(x*getResources().getDisplayMetrics().density+0.5f);}
 private TextView label(String s,int size){TextView t=new TextView(this);t.setText(s);t.setTextSize(size);t.setTextColor(0xff16477e);t.setPadding(dp(12),dp(8),dp(12),dp(8));return t;}
 private void showPage(String p){pageTitle.setText(p);body.setText(p.equals("Ana Sayfa")?"Güvenle yükselen yaşam alanları":p.equals("Kurumsal")?"Kumtaş İnşaat • 2004":"Bu bölümün yerel içeriği hazırlanıyor.");}
 private void listen(){if(checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED){requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO},101);return;}if(active!=-1)return;requested=++sequence;startNative(requested);}
 @Override public void onCreate(Bundle b){super.onCreate(b);commands=new CommandEngine(getSharedPreferences("commands",0));getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);setVolumeControlStream(AudioManager.STREAM_VOICE_CALL); AudioManager am=(AudioManager)getSystemService(AUDIO_SERVICE); am.setMode(AudioManager.MODE_IN_COMMUNICATION); am.setSpeakerphoneOn(true); int maxCall=am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL); am.setStreamVolume(AudioManager.STREAM_VOICE_CALL,Math.max(am.getStreamVolume(AudioManager.STREAM_VOICE_CALL),Math.round(maxCall*0.85f)),0);
 LinearLayout root=new LinearLayout(this);root.setOrientation(1);root.setBackgroundColor(0xffffffff);root.setPadding(dp(16),dp(8),dp(16),dp(12));
 getWindow().setStatusBarColor(0xff16477e);getWindow().setNavigationBarColor(0xff16477e);
 ImageView logo=new ImageView(this);logo.setImageResource(R.drawable.kumtas);logo.setScaleType(ImageView.ScaleType.FIT_CENTER);root.addView(logo,new LinearLayout.LayoutParams(-1,dp(76)));
 TextView banner=label("KUMTAŞ İNŞAAT",22);banner.setGravity(Gravity.CENTER);banner.setTypeface(null,1);root.addView(banner);
 TextView slogan=label("Güvenle yükselen yaşam alanları",14);slogan.setGravity(Gravity.CENTER);root.addView(slogan);
 HorizontalScrollView nav=new HorizontalScrollView(this);nav.setHorizontalScrollBarEnabled(false);LinearLayout tabs=new LinearLayout(this);tabs.setOrientation(0);
 for(String p:pages){Button tab=new Button(this);tab.setText(p);tab.setAllCaps(false);tab.setTextColor(0xff16477e);tab.setOnClickListener(v->showPage(p));tabs.addView(tab,new LinearLayout.LayoutParams(-2,dp(48)));}nav.addView(tabs);root.addView(nav);
 ScrollView scroll=new ScrollView(this);LinearLayout section=new LinearLayout(this);section.setOrientation(1);section.setPadding(dp(4),dp(12),dp(4),dp(12));pageTitle=label("",24);pageTitle.setTypeface(null,1);body=label("",18);section.addView(pageTitle);section.addView(body);scroll.addView(section);root.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
 LinearLayout panel=new LinearLayout(this);panel.setOrientation(1);panel.setPadding(dp(12),dp(12),dp(12),dp(12));android.graphics.drawable.GradientDrawable bg=new android.graphics.drawable.GradientDrawable();bg.setColor(0xffeef4fb);bg.setCornerRadius(dp(18));panel.setBackground(bg);
 TextView yakut=label("YAKUT",26);yakut.setTypeface(null,1);yakut.setGravity(Gravity.CENTER);panel.addView(yakut);TextView sub=label("Dijital asistanınız",14);sub.setGravity(Gravity.CENTER);panel.addView(sub);status=label("Ses motoru hazırlanıyor",16);status.setGravity(Gravity.CENTER);panel.addView(status);diagnostic=label("Algılanan komut burada görünecek",13);panel.addView(diagnostic);
 LinearLayout controls=new LinearLayout(this);for(String cmd:new String[]{"Dur","Sus","Devam et"}){Button btn=new Button(this);btn.setAllCaps(false);btn.setText(cmd);btn.setTextColor(0xff16477e);btn.setOnClickListener(v->{if(cmd.equals("Devam et")){voice.resume();status.setText("Devam ediyor");}else{voice.pause();status.setText("Duraklatıldı");}});controls.addView(btn,new LinearLayout.LayoutParams(0,dp(48),1));}panel.addView(controls);Button teach=new Button(this);teach.setText("Komut öğret");teach.setOnClickListener(v->{String[] names={"dur","sus","devam et","yakut"};new android.app.AlertDialog.Builder(this).setTitle("Öğretilecek komut").setItems(names,(d,i)->{voice.pause();commands.train(names[i]);diagnostic.setText("Şimdi söyle: "+names[i]);}).show();});panel.addView(teach);root.addView(panel);
 setContentView(root);showPage(pages[0]);initTts();listen();}
 @Override public void onRequestPermissionsResult(int c,String[] p,int[] g){super.onRequestPermissionsResult(c,p,g);if(c==101&&g.length>0&&g[0]==PackageManager.PERMISSION_GRANTED)listen();else status.setText("Mikrofon izni gerekli");}
 @Override protected void onPause(){foreground=false;active=-1;requested=-1;super.onPause();}
 @Override protected void onResume(){super.onResume();foreground=true;if(status!=null&&checkSelfPermission(Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED)listen();}
 @Override protected void onDestroy(){foreground=false;active=-1;requested=-1;speechWorker.execute(()->{if(engine!=null)engine.release();});speechWorker.shutdown();utterance++;if(tts!=null){tts.stop();tts.shutdown();}voice.close(); AudioManager am=(AudioManager)getSystemService(AUDIO_SERVICE); am.setMode(AudioManager.MODE_NORMAL); super.onDestroy();}
}
