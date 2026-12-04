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
 private Model model;
 private TextView status, transcript, page;
 private Button toggle;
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
 StorageService.unpack(this,"vosk-model-small-tr-0.3","yakut-tr-model",m->{if(destroyed){m.close();return;}model=m;startMic();},e->status.setText("Model hatası: "+e.getMessage()));
 }
 private void startMic(){
 if(destroyed||running||model==null)return;
 if(checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED){requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO},1);return;}
 running=true;toggle.setText("Dinlemeyi durdur");worker.execute(this::listen);
 }
 @Override public void onRequestPermissionsResult(int r,String[] p,int[] g){super.onRequestPermissionsResult(r,p,g);if(r==1&&g.length>0&&g[0]==PackageManager.PERMISSION_GRANTED)startMic();}
 private void listen(){
 AudioRecord mic=null; AcousticEchoCanceler aec=null; NoiseSuppressor ns=null;
 try(Recognizer rec=new Recognizer(model,16000f)){
 int min=AudioRecord.getMinBufferSize(16000,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT);
 mic=new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION,16000,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT,Math.max(min,6400));
 if(mic.getState()!=AudioRecord.STATE_INITIALIZED)throw new IllegalStateException("Mikrofon açılamadı");
 if(AcousticEchoCanceler.isAvailable()){aec=AcousticEchoCanceler.create(mic.getAudioSessionId());if(aec!=null)aec.setEnabled(true);}
 if(NoiseSuppressor.isAvailable()){ns=NoiseSuppressor.create(mic.getAudioSessionId());if(ns!=null)ns.setEnabled(true);}
 mic.startRecording();runOnUiThread(()->status.setText("Dinliyorum — çevrimdışı Türkçe"));
 short[] pcm=new short[320];String last="";
 while(running&&!destroyed){
 int n=mic.read(pcm,0,pcm.length);if(n<0)throw new IllegalStateException("Mikrofon: "+n);if(n==0)continue;
 boolean fin=rec.acceptWaveForm(pcm,n);
 String t=new JSONObject(fin?rec.getResult():rec.getPartialResult()).optString(fin?"text":"partial");
 if(!t.isEmpty()&&(fin||!t.equals(last))){last=t;runOnUiThread(()->{transcript.setText(t);if(fin)command(t);});}
 if(fin)last="";
 }
 }catch(Exception e){runOnUiThread(()->status.setText("Hata: "+e.getMessage()));}
 finally{if(mic!=null){try{mic.stop();}catch(Exception ignored){}if(aec!=null)aec.release();if(ns!=null)ns.release();mic.release();}running=false;runOnUiThread(()->toggle.setText("Dinlemeyi başlat"));}
 }
 private void command(String text){String t=text.toLowerCase(new Locale("tr","TR")).trim();if(t.startsWith("yakut "))t=t.substring(6).trim();if(t.equals("dur")||t.equals("sus")||t.equals("devam et")){status.setText("Komut algılandı: "+t);return;}for(String p:pages){if(t.equals(p.toLowerCase(new Locale("tr","TR")))){page.setText(p);return;}}}
 @Override protected void onDestroy(){destroyed=true;running=false;worker.execute(()->{if(model!=null)model.close();});worker.shutdown();super.onDestroy();}
}
