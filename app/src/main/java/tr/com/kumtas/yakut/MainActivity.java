package tr.com.kumtas.yakut;
import android.Manifest;
import android.app.Activity;
import android.os.Bundle;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.webkit.*;
import android.speech.*;
import android.widget.*;
import android.view.*;
import androidx.webkit.*;
import org.json.*;
import java.util.Collections;
import java.util.ArrayList;

public class MainActivity extends Activity {
 private static final String HOST="xn--kentseldnm-lcb7ea99k.com.tr", BASE="https://"+HOST;
 private WebView web; private SpeechRecognizer speech; private PermissionRequest pending;
 private JavaScriptReplyProxy reply; private int active=-1, waiting=-1; private boolean permissionInFlight=false; private final android.os.Handler handler=new android.os.Handler(android.os.Looper.getMainLooper()); private int generation=0; private int requested=-1;
 private boolean trusted(Uri u){return "https".equals(u.getScheme())&&(HOST.equals(u.getHost())||("www."+HOST).equals(u.getHost()));}
 private void send(int id,String type,String value){try{if(reply!=null)reply.postMessage(new JSONObject().put("id",id).put("type",type).put("text",value).toString());}catch(Exception ignored){}}
 private void stop(){generation++;active=-1;if(speech!=null){speech.cancel();speech.destroy();speech=null;}}
 private void start(int id){
  stop(); if(checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED){waiting=id;permissionInFlight=true;requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO},101);return;}
  if(!SpeechRecognizer.isRecognitionAvailable(this)){Toast.makeText(this,"Türkçe konuşma tanıma servisi bulunamadı",Toast.LENGTH_LONG).show();send(id,"error","service-not-allowed");send(id,"end","");return;}
  active=id;final int token=generation;((android.media.AudioManager)getSystemService(AUDIO_SERVICE)).setMode(android.media.AudioManager.MODE_NORMAL);try{speech=SpeechRecognizer.createSpeechRecognizer(this);}catch(Exception e){send(id,"error","service-not-allowed");stop();send(id,"end","");return;}
  speech.setRecognitionListener(new RecognitionListener(){
   public void onReadyForSpeech(Bundle b){if(active==id&&generation==token)send(id,"start","");}
   public void onBeginningOfSpeech(){if(active==id&&generation==token)send(id,"speechstart","");}
   public void onRmsChanged(float x){} public void onBufferReceived(byte[] b){}
   public void onEndOfSpeech(){if(active==id&&generation==token)send(id,"speechend","");}
   public void onError(int e){if(active!=id||generation!=token)return;android.util.Log.w("YakutMic","Recognition error "+e);stop();if(e==SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS){send(id,"error","not-allowed");send(id,"end","");}else restart(id, e==SpeechRecognizer.ERROR_RECOGNIZER_BUSY?700:350);}
   private String text(Bundle b){ArrayList<String> a=b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);return a==null||a.isEmpty()?"":a.get(0);}
   public void onResults(Bundle b){if(active!=id||generation!=token)return;String value=text(b);stop();send(id,"final",value);send(id,"speechend","");restart(id,350);}
   public void onPartialResults(Bundle b){if(active==id&&generation==token)send(id,"partial",text(b));}
   public void onEvent(int e,Bundle b){}
  });
  Intent i=new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);i.putExtra(RecognizerIntent.EXTRA_LANGUAGE,"tr-TR");i.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS,true);try{speech.startListening(i);}catch(Exception e){send(id,"error","audio-capture");send(id,"end","");stop();}
 }
 private void restart(int id,long delay){int ticket=generation;handler.postDelayed(()->{if(requested==id&&generation==ticket)start(id);},delay);}
 private static final String BRIDGE="(()=>{window.KumtasNativeBridge={};let seq=Math.floor(Math.random()*1000000000),current;class R{start(){this.id=++seq;this.results=[];current=this;NativeSpeech.postMessage(JSON.stringify({id:this.id,action:'start'}))}abort(){NativeSpeech.postMessage(JSON.stringify({id:this.id,action:'stop'}));let r=this;setTimeout(()=>r.onend?.(),0)}stop(){this.abort()}}NativeSpeech.onmessage=e=>{let m=JSON.parse(e.data),r=current;if(!r||r.id!==m.id)return;if(m.type==='partial'||m.type==='final'){let a=[{transcript:m.text,confidence:0.9}];a.isFinal=m.type==='final';let i=r.results.length;if(i&&!r.results[i-1].isFinal)i--;r.results[i]=a;r.onresult?.({resultIndex:i,results:r.results.slice()})}else if(m.type==='error')r.onerror?.({error:m.text});else if(m.type==='start'){if(!r.started){r.started=true;r.onstart?.()}}else r['on'+m.type]?.()};window.SpeechRecognition=window.webkitSpeechRecognition=R;})();";
 private void style(){web.evaluateJavascript("(()=>{if(document.getElementById('apk-style'))return;let s=document.createElement('style');s.id='apk-style';s.textContent='.footer,.float-wa{display:none!important}';document.head.append(s);})()",null);}
 private void page(String p){requested=-1;stop();web.loadUrl(BASE+"/"+p+"?yakutapk=1");}
 @Override public void onCreate(Bundle b){super.onCreate(b);getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);setVolumeControlStream(android.media.AudioManager.STREAM_MUSIC);
 LinearLayout root=new LinearLayout(this);root.setOrientation(1);root.setBackgroundColor(0xfff5f8fc);
 TextView title=new TextView(this);title.setText("KUMTAŞ İNŞAAT  |  YAKUT");title.setTextColor(0xff16477e);title.setTextSize(21);title.setGravity(Gravity.CENTER);title.setPadding(8,22,8,16);/* Original site header and typography are retained. */
 web=new WebView(this);root.addView(web,new LinearLayout.LayoutParams(-1,0,1));web.getSettings().setJavaScriptEnabled(true);web.getSettings().setDomStorageEnabled(true);web.getSettings().setMediaPlaybackRequiresUserGesture(false);
 if(WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)&&WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)){
 WebViewCompat.addWebMessageListener(web,"NativeSpeech",new java.util.HashSet<>(java.util.Arrays.asList(BASE,"https://www."+HOST)),(v,m,o,main,r)->{if(!main||!trusted(o))return;try{JSONObject j=new JSONObject(m.getData());reply=r;int id=j.getInt("id");String action=j.getString("action");runOnUiThread(()->{if("start".equals(action)){requested=id;stop();restart(id,250);}else if(requested==id){requested=-1;stop();}});}catch(Exception ignored){}});
 WebViewCompat.addDocumentStartJavaScript(web,BRIDGE,new java.util.HashSet<>(java.util.Arrays.asList(BASE,"https://www."+HOST)));}
 web.setWebViewClient(new WebViewClient(){public boolean shouldOverrideUrlLoading(WebView v,WebResourceRequest r){if(trusted(r.getUrl()))return false;try{startActivity(new Intent(Intent.ACTION_VIEW,r.getUrl()));}catch(Exception ignored){}return true;}public void onPageFinished(WebView v,String url){if(trusted(Uri.parse(url)))style();}});
 web.setWebChromeClient(new WebChromeClient(){public void onPermissionRequest(PermissionRequest r){runOnUiThread(()->{if(!trusted(r.getOrigin())){r.deny();return;}if(checkSelfPermission(Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED)r.grant(new String[]{PermissionRequest.RESOURCE_AUDIO_CAPTURE});else{pending=r;permissionInFlight=true;requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO},102);}});}});
 HorizontalScrollView scroll=new HorizontalScrollView(this);LinearLayout nav=new LinearLayout(this);scroll.addView(nav);String[] labels={"Ana Sayfa","Kurumsal","Hizmetler","Projeler","Bölgeler","İletişim","Başvuru"};String[] paths={"index.html","kurumsal.html","hizmetlerimiz.html","projelerimiz.html","bolgelerimiz.html","iletisim.html","basvuru.html"};for(int k=0;k<labels.length;k++){final String p=paths[k];Button btn=new Button(this);btn.setText(labels[k]);btn.setOnClickListener(v->page(p));nav.addView(btn);}/* Original site menu is retained. */setContentView(root);if(checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED){permissionInFlight=true;requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO},103);}else page("index.html");}
 @Override public void onRequestPermissionsResult(int c,String[] p,int[] g){super.onRequestPermissionsResult(c,p,g);boolean ok=g.length>0&&g[0]==PackageManager.PERMISSION_GRANTED;if(c==103){permissionInFlight=false;page("index.html");return;}if(c==101&&waiting!=-1){permissionInFlight=false;int id=waiting;waiting=-1;if(ok){web.reload();}else{send(id,"error","not-allowed");send(id,"end","");}}if(c==102&&pending!=null){permissionInFlight=false;if(ok)pending.grant(new String[]{PermissionRequest.RESOURCE_AUDIO_CAPTURE});else pending.deny();pending=null;}}
 @Override protected void onPause(){if(!permissionInFlight){requested=-1;stop();web.onPause();}super.onPause();}
 @Override protected void onResume(){super.onResume();if(web!=null)web.onResume();}
 @Override public void onBackPressed(){if(web.canGoBack())web.goBack();else super.onBackPressed();}
 @Override protected void onDestroy(){requested=-1;stop();web.destroy();super.onDestroy();}
}
