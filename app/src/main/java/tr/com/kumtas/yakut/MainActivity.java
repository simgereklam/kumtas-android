package tr.com.kumtas.yakut;
import android.Manifest;
import android.app.Activity;
import android.os.Bundle;
import android.content.pm.PackageManager;
import android.media.*;
import android.media.audiofx.*;
import android.widget.*;
import android.view.Gravity;
import org.json.JSONObject;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;

public class MainActivity extends Activity {
 private final ExecutorService worker=Executors.newSingleThreadExecutor();
 private volatile boolean running=false, destroyed=false;
 private tr.com.kumtas.yakut.stt.WhisperRecognizer whisper;
 private final java.util.concurrent.atomic.AtomicBoolean transcribing=new java.util.concurrent.atomic.AtomicBoolean();
 private volatile boolean micBusy=false;
 private volatile boolean permissionPending=false;
 private TextView status, transcript, page;
 private Button toggle;
 private tr.com.kumtas.yakut.audio.AudioPlaybackManager playback;
 private final ExecutorService answers=Executors.newSingleThreadExecutor();
 private final java.util.concurrent.atomic.AtomicInteger turn=new java.util.concurrent.atomic.AtomicInteger();
 private final org.json.JSONArray history=new org.json.JSONArray();
 private final String[] pages={"Ana Sayfa","Kurumsal","Kentsel Dönüşüm","Hizmetlerimiz","Bölgelerimiz","Projelerimiz","İmar Planı","Malzemeler","Sık Sorulan Sorular","İletişim","Ücretsiz Keşif"};
 @Override public void onCreate(Bundle b){
 super.onCreate(b);
 playback=new tr.com.kumtas.yakut.audio.AudioPlaybackManager(this);
 LinearLayout root=new LinearLayout(this); root.setOrientation(1); root.setPadding(24,48,24,24); root.setBackgroundColor(0xffffffff);
 TextView title=new TextView(this); title.setText("KUMTAŞ İNŞAAT"); title.setTextSize(28); title.setTextColor(0xff16477e); title.setGravity(Gravity.CENTER); root.addView(title);
 page=new TextView(this); page.setText("Ana Sayfa"); page.setTextSize(22); root.addView(page);
 Spinner menu=new Spinner(this); menu.setAdapter(new ArrayAdapter<String>(this,android.R.layout.simple_spinner_dropdown_item,pages)); root.addView(menu);
 menu.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener(){public void onNothingSelected(android.widget.AdapterView<?> p){} public void onItemSelected(android.widget.AdapterView<?> p,android.view.View v,int i,long id){page.setText(pages[i]);}});
 status=new TextView(this); status.setText("Türkçe model hazırlanıyor"); root.addView(status);
 transcript=new TextView(this); transcript.setTextSize(22); root.addView(transcript);
 toggle=new Button(this); toggle.setText("Dinlemeyi durdur"); toggle.setOnClickListener(v->{if(running){running=false;}else startMic();}); root.addView(toggle);
 setContentView(root);
 whisper=new tr.com.kumtas.yakut.stt.WhisperRecognizer(this);
 whisper.loadModelAsync("models/ggml-base.bin",(ok,ms)->runOnUiThread(()->status.setText(ok?"Türkçe Whisper hazır":"Whisper model hatası")));
 startMic();
 }
 private void startMic(){
 if(destroyed||running||micBusy)return;
 if(checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED){if(!permissionPending){permissionPending=true;requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO},1);}return;}
 running=true;micBusy=true;toggle.setText("Dinlemeyi durdur");worker.execute(this::listen);
 }
 @Override public void onRequestPermissionsResult(int r,String[] p,int[] g){super.onRequestPermissionsResult(r,p,g);permissionPending=false;if(r==1&&g.length>0&&g[0]==PackageManager.PERMISSION_GRANTED)startMic();}
 private void listen(){
 AudioRecord mic=null; AcousticEchoCanceler aec=null; NoiseSuppressor ns=null;
 tr.com.kumtas.yakut.vad.SileroVad vad=null;
 tr.com.kumtas.yakut.command.CommandRecognizer kws=null;
 try{
 int min=AudioRecord.getMinBufferSize(16000,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT);
 mic=new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION,16000,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT,Math.max(min,6400));
 if(mic.getState()!=AudioRecord.STATE_INITIALIZED)throw new IllegalStateException("Mikrofon açılamadı");
 if(AcousticEchoCanceler.isAvailable()){aec=AcousticEchoCanceler.create(mic.getAudioSessionId());if(aec!=null)aec.setEnabled(true);}
 if(NoiseSuppressor.isAvailable()){ns=NoiseSuppressor.create(mic.getAudioSessionId());if(ns!=null)ns.setEnabled(true);}
 mic.startRecording();
 kws=new tr.com.kumtas.yakut.command.CommandRecognizer(getAssets(),"models/kws_tr_commands.tflite");
 final tr.com.kumtas.yakut.command.CommandRecognizer engine=kws;
 final tr.com.kumtas.yakut.audio.PcmRingBuffer ring=new tr.com.kumtas.yakut.audio.PcmRingBuffer(16000);
 long nextKws=0,lastKws=0;
 vad=new tr.com.kumtas.yakut.vad.SileroVad(getAssets(),"models/silero_vad.onnx");
 final String modelStatus="Silero: "+(vad.isReady()?"OK":vad.getLoadError())+" | KWS: "+(engine.isReady()?"OK":engine.getLoadError());
 android.util.Log.i("YakutModels",modelStatus);
 short[] pcm=new short[512];int filled=0,silent=0;boolean speaking=false,commandFired=false;
 java.io.ByteArrayOutputStream utterance=new java.io.ByteArrayOutputStream();
 runOnUiThread(()->status.setText("Dinliyorum — "+modelStatus));
 while(running&&!destroyed){
 int n=mic.read(pcm,filled,pcm.length-filled);if(n<0)throw new IllegalStateException("Mikrofon: "+n);if(n==0)continue;
 filled+=n;if(filled<512)continue;filled=0;n=512;
 ring.write(pcm,0,n);
 long tick=android.os.SystemClock.elapsedRealtime();
 if(engine.isReady()&&ring.availableSamples()==16000&&tick>=nextKws){
 nextKws=tick+160;
 float[] scores=engine.predict(ring.readLatest(16000));
 int best=0;for(int i=1;i<scores.length;i++)if(scores[i]>scores[best])best=i;
 if(best>0&&scores[best]>=(best==2?0.65f:0.85f)&&tick-lastKws>=900){
 lastKws=tick;commandFired=true;String cmd=new String[]{"","dur","sus","devam et","yakut"}[best];
 runOnUiThread(()->command(cmd));
 }
 }
 float probability=vad.infer(pcm);
 if(probability<0){double energy=0;for(short sample:pcm){double v=sample/32768.0;energy+=v*v;}probability=Math.sqrt(energy/pcm.length)>0.012?0.8f:0.1f;}
 if(probability>=0.5f&&!speaking){speaking=true;silent=0;utterance.reset();short[] pre=ring.readLatest(Math.min(4096,ring.availableSamples()));for(short v:pre){utterance.write(v&255);utterance.write((v>>>8)&255);}}
 else if(speaking){for(short v:pcm){utterance.write(v&255);utterance.write((v>>>8)&255);}}
 if(speaking){silent=probability<0.35f?silent+1:0;if(silent>=12||utterance.size()>=320000){speaking=false;byte[] bytes=utterance.toByteArray();utterance.reset();if(!commandFired&&bytes.length>=9600&&whisper.isModelReady()&&transcribing.compareAndSet(false,true)){short[] speech=new short[bytes.length/2];for(int i=0;i<speech.length;i++)speech[i]=(short)((bytes[2*i]&255)|(bytes[2*i+1]<<8));final int generation=turn.get();whisper.transcribeAsync(speech,(t,ms)->{transcribing.set(false);if(!t.trim().isEmpty())runOnUiThread(()->{if(!destroyed&&generation==turn.get()){transcript.setText(t);command(t);}});});}commandFired=false;silent=0;}}
 else if(tick-lastKws>1000)commandFired=false;
 }
 }catch(Exception e){runOnUiThread(()->status.setText("Hata: "+e.getMessage()));}
 finally{if(kws!=null)kws.close();if(vad!=null)vad.close();if(mic!=null){try{mic.stop();}catch(Exception ignored){}if(aec!=null)aec.release();if(ns!=null)ns.release();mic.release();}running=false;micBusy=false;runOnUiThread(()->toggle.setText("Dinlemeyi başlat"));}
 }
 private String control(String text){String t=text.toLowerCase(new Locale("tr","TR")).replaceAll("[\\p{Punct}]+$","").trim();if(t.startsWith("yakut "))t=t.substring(6).trim();return t.equals("dur")||t.equals("sus")||t.equals("devam et")?t:"";}
 private void command(String text){String t=text.toLowerCase(new Locale("tr","TR")).trim();if(t.startsWith("yakut "))t=t.substring(6).trim();if(t.equals("dur")||t.equals("sus")||t.equals("devam et")){if(t.equals("devam et")){playback.resume();}else{turn.incrementAndGet();playback.pause();}status.setText("Komut algılandı: "+t);return;}for(String p:pages){if(t.equals(p.toLowerCase(new Locale("tr","TR")))){page.setText(p);return;}}if(t.isEmpty()||t.equals("yakut"))return;
 playback.cancel();
 final int ticket=turn.incrementAndGet();final String question=text;final String context="Kumtaş İnşaat Android uygulaması. Sayfa: "+page.getText();
 status.setText("Yanıt hazırlanıyor");
 answers.execute(()->{try{
 if(ticket!=turn.get())return;
 String answer=YakutApi.ask(question,context,false,history);
 if(answer.contains("WEB_ARAMASI_GEREKLI"))answer=YakutApi.ask(question,context,true,history);
 if(ticket!=turn.get())return;
 history.put(new JSONObject().put("role","user").put("text",question));history.put(new JSONObject().put("role","assistant").put("text",answer));while(history.length()>8)history.remove(0);
 final String result=answer;runOnUiThread(()->{if(!destroyed&&ticket==turn.get())status.setText(result);});
 }catch(Exception e){runOnUiThread(()->{if(!destroyed&&ticket==turn.get())status.setText("Bağlantı hatası: "+e.getMessage());});}});
 }
 @Override protected void onDestroy(){destroyed=true;if(playback!=null)playback.cancel();turn.incrementAndGet();answers.shutdownNow();running=false;worker.execute(()->{if(whisper!=null)whisper.release();});worker.shutdown();super.onDestroy();}
}
