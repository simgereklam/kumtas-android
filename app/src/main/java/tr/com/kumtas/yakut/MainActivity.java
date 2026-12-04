package tr.com.kumtas.yakut;
import android.Manifest;
import android.app.Activity;
import android.os.Bundle;
import android.content.pm.PackageManager;
import android.media.*;
import android.media.audiofx.*;
import android.widget.*;
import android.view.Gravity;
import org.vosk.Model;
import org.vosk.Recognizer;
import org.vosk.android.StorageService;
import org.json.JSONObject;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;

public class MainActivity extends Activity {
 private final ExecutorService worker=Executors.newSingleThreadExecutor();
 private volatile boolean running=false, destroyed=false;
 private volatile Model model;
 private volatile boolean micBusy=false;
 private volatile boolean permissionPending=false;
 private TextView status, transcript, page;
 private Button toggle;
 private final ExecutorService answers=Executors.newSingleThreadExecutor();
 private final java.util.concurrent.atomic.AtomicInteger turn=new java.util.concurrent.atomic.AtomicInteger();
 private final org.json.JSONArray history=new org.json.JSONArray();
 private final String[] pages={"Ana Sayfa","Kurumsal","Kentsel Dönüşüm","Hizmetlerimiz","Bölgelerimiz","Projelerimiz","İmar Planı","Malzemeler","Sık Sorulan Sorular","İletişim","Ücretsiz Keşif"};
 @Override public void onCreate(Bundle b){
 super.onCreate(b);
 LinearLayout root=new LinearLayout(this); root.setOrientation(1); root.setPadding(24,48,24,24); root.setBackgroundColor(0xffffffff);
 TextView title=new TextView(this); title.setText("KUMTAŞ İNŞAAT"); title.setTextSize(28); title.setTextColor(0xff16477e); title.setGravity(Gravity.CENTER); root.addView(title);
 page=new TextView(this); page.setText("Ana Sayfa"); page.setTextSize(22); root.addView(page);
 Spinner menu=new Spinner(this); menu.setAdapter(new ArrayAdapter<String>(this,android.R.layout.simple_spinner_dropdown_item,pages)); root.addView(menu);
 menu.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener(){public void onNothingSelected(android.widget.AdapterView<?> p){} public void onItemSelected(android.widget.AdapterView<?> p,android.view.View v,int i,long id){page.setText(pages[i]);}});
 status=new TextView(this); status.setText("Türkçe model hazırlanıyor"); root.addView(status);
 transcript=new TextView(this); transcript.setTextSize(22); root.addView(transcript);
 toggle=new Button(this); toggle.setText("Dinlemeyi durdur"); toggle.setOnClickListener(v->{if(running){running=false;}else startMic();}); root.addView(toggle);
 setContentView(root);
 startMic();
 StorageService.unpack(this,"vosk-model-small-tr-0.3","yakut-tr-model",m->{if(destroyed){m.close();return;}model=m;startMic();},e->{running=false;status.setText("Model hatası: "+e.getMessage());});
 }
 private void startMic(){
 if(destroyed||running||micBusy)return;
 if(checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED){if(!permissionPending){permissionPending=true;requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO},1);}return;}
 running=true;micBusy=true;toggle.setText("Dinlemeyi durdur");worker.execute(this::listen);
 }
 @Override public void onRequestPermissionsResult(int r,String[] p,int[] g){super.onRequestPermissionsResult(r,p,g);permissionPending=false;if(r==1&&g.length>0&&g[0]==PackageManager.PERMISSION_GRANTED)startMic();}
 private void listen(){
 AudioRecord mic=null; AcousticEchoCanceler aec=null; NoiseSuppressor ns=null;
 Recognizer rec=null, commands=null;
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
 java.util.ArrayDeque<short[]> pre=new java.util.ArrayDeque<>();
 short[] warm=new short[320];
 while(model==null&&running&&!destroyed){int n=mic.read(warm,0,warm.length);if(n<0)throw new IllegalStateException("Mikrofon: "+n);if(n>0){pre.add(java.util.Arrays.copyOf(warm,n));if(pre.size()>50)pre.removeFirst();}}
 if(!running||destroyed)return;
 rec=new Recognizer(model,16000f);
 commands=new Recognizer(model,16000f,"[\"dur\",\"sus\",\"devam et\",\"yakut dur\",\"yakut sus\",\"yakut devam et\",\"[unk]\"]");
 for(short[] frame:pre){rec.acceptWaveForm(frame,frame.length);commands.acceptWaveForm(frame,frame.length);}
 runOnUiThread(()->status.setText("Dinliyorum — çevrimdışı Türkçe"));
 short[] pcm=new short[320];String last="", candidate="", fired="";long since=0;
 while(running&&!destroyed){
 int n=mic.read(pcm,0,pcm.length);if(n<0)throw new IllegalStateException("Mikrofon: "+n);if(n==0)continue;
 ring.write(pcm,0,n);
 long tick=android.os.SystemClock.elapsedRealtime();
 if(engine.isReady()&&ring.availableSamples()==16000&&tick>=nextKws){
 nextKws=tick+160;
 float[] scores=engine.predict(ring.readLatest(16000));
 int best=0;for(int i=1;i<scores.length;i++)if(scores[i]>scores[best])best=i;
 if(best>0&&scores[best]>=0.85f&&tick-lastKws>=900){
 lastKws=tick;String cmd=new String[]{"","dur","sus","devam et","yakut"}[best];
 runOnUiThread(()->command(cmd));
 }
 }
 boolean fin=rec.acceptWaveForm(pcm,n);
 String t=new JSONObject(fin?rec.getResult():rec.getPartialResult()).optString(fin?"text":"partial");
 boolean commandFinal=commands.acceptWaveForm(pcm,n);
 String restricted=new JSONObject(commandFinal?commands.getResult():commands.getPartialResult()).optString(commandFinal?"text":"partial");
 String key=control(t);
 if(key.isEmpty()&&(t.equals("su")||t.equals("rus")||t.equals("yakut su")||t.equals("yakut rus"))&&control(restricted).equals("sus"))key="sus";
 final String detected=key;
 long now=android.os.SystemClock.elapsedRealtime();
 if(!key.equals(candidate)){candidate=key;since=now;}
 if(!key.isEmpty()&&!key.equals(fired)&&(fin||now-since>=100)){fired=key;runOnUiThread(()->command(detected));}
 if(!t.isEmpty()&&(fin||!t.equals(last))){last=t;final boolean dispatch=fin&&key.isEmpty()&&fired.isEmpty();runOnUiThread(()->{transcript.setText(t);if(dispatch)command(t);});}
 if(fin){last="";candidate="";fired="";since=0;}
 }
 }catch(Exception e){runOnUiThread(()->status.setText("Hata: "+e.getMessage()));}
 finally{if(kws!=null)kws.close();if(commands!=null)commands.close();if(rec!=null)rec.close();if(mic!=null){try{mic.stop();}catch(Exception ignored){}if(aec!=null)aec.release();if(ns!=null)ns.release();mic.release();}running=false;micBusy=false;runOnUiThread(()->toggle.setText("Dinlemeyi başlat"));}
 }
 private String control(String text){String t=text.toLowerCase(new Locale("tr","TR")).trim();if(t.startsWith("yakut "))t=t.substring(6).trim();return t.equals("dur")||t.equals("sus")||t.equals("devam et")?t:"";}
 private void command(String text){String t=text.toLowerCase(new Locale("tr","TR")).trim();if(t.startsWith("yakut "))t=t.substring(6).trim();if(t.equals("dur")||t.equals("sus")||t.equals("devam et")){if(!t.equals("devam et"))turn.incrementAndGet();status.setText("Komut algılandı: "+t);return;}for(String p:pages){if(t.equals(p.toLowerCase(new Locale("tr","TR")))){page.setText(p);return;}}if(t.isEmpty()||t.equals("yakut"))return;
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
 @Override protected void onDestroy(){destroyed=true;turn.incrementAndGet();answers.shutdownNow();running=false;worker.execute(()->{if(model!=null)model.close();});worker.shutdown();super.onDestroy();}
}
