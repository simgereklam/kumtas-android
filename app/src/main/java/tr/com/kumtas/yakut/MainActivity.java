
package tr.com.kumtas.yakut;

import android.Manifest;
import android.app.Activity;
import android.os.Bundle;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.media.AudioManager;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.PermissionRequest;
import android.webkit.JavascriptInterface;
import android.view.WindowManager;
import android.media.AudioRecord;
import android.media.AudioFormat;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;
import androidx.webkit.JavaScriptReplyProxy;
import com.k2fsa.sherpa.onnx.*;
import org.json.JSONObject;
import java.util.Arrays;
import java.util.HashSet;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;

public class MainActivity extends Activity {


    private android.widget.TextView status, answerView;
    private EmelPlayer emel;
    private int nativeSeq=100000;
    private boolean paused=false;
    private String lastAnswer="";
    private long lastFallbackAt=0;
    private static final String FALLBACK="Bu soruya ait hazır bir cevabım bulunmuyor.";
    private final String[][] faq = new String[][]{{"Müteahhit seçerken nelere dikkat edilmeli?","Yetki belgesi, tamamlanmış projeler, mali yeterlilik, teknik kadro ve sözleşme güvenceleri birlikte incelenmelidir."},
{"Zemin etüdü neden yapılır?","Zeminin taşıma özelliklerini ve yerel koşullarını belirlemek, temel ve taşıyıcı sistem tasarımına veri sağlamak için yapılır."},
{"Müteahhit işi yarım bırakırsa ne olur?","Sözleşme, teminatlar ve işin gerçekleşme durumu incelenmelidir. Hak kaybı yaşamamak için uzman hukuk desteği alınmalıdır."},
{"Su yalıtımı neden önemlidir?","Su yalıtımı yapı elemanlarını nem ve su etkisinden korumaya yardımcı olur. Temel, çatı ve ıslak hacimlerde uygun detaylar uygulanmalıdır."},
{"Ses yalıtımı nasıl sağlanır?","Duvar, döşeme, tesisat ve birleşim detayları birlikte tasarlanarak hava ve darbe kaynaklı ses geçişi azaltılabilir."},
{"Daire paylaşımı nasıl belirlenir?","Arsa payları, imar koşulları, bağımsız bölüm değerleri ve maliklerle yapılan anlaşma birlikte değerlendirilir."},
{"İnşaat gecikirse ne yapılmalı?","Sözleşmedeki teslim tarihi, gecikme hükümleri ve gerçekleşen iş programı incelenmelidir."},
{"Tapu devri ne zaman yapılmalı?","Tapu devrinin zamanı ve koşulları sözleşmede açıkça belirlenmeli, işlem öncesinde hukuki güvence değerlendirilmelidir."},
{"Yapı denetimi ne yapar?","Yapının proje ve ilgili teknik kurallara uygunluğunu denetler."},
{"Beton numunesi neden alınır?","Betonun dayanımının kontrol edilmesi için numuneler alınır ve laboratuvarda test edilir."},
{"Donatı pas payı nedir?","Beton yüzeyi ile donatı arasındaki koruyucu beton kalınlığıdır."},
{"Teminat mektubu ne işe yarar?","Sözleşmede belirtilen yükümlülükler için belirli koşullarda mali güvence sağlar."},
{"İş programı nedir?","İnşaat aşamalarının sürelerini ve birbirleriyle ilişkisini gösteren plandır."},
{"Geçici kabul nedir?","Tamamlanan işin sözleşme koşullarına göre incelenmesi ve varsa eksiklerinin belirlenmesi aşamasıdır."},
{"Teslimde nelere bakılmalı?","Bağımsız bölüm, tesisatlar, ortak alanlar, sözleşmedeki malzemeler ve teslim belgeleri kontrol edilmelidir."},
{"Brüt ve net alan farkı nedir?","Net alan kullanılabilir iç alanı ifade eder. Brüt alan hesabının kapsamı kullanılan tanıma göre değişebilir."},
{"İpotekli daire dönüşüme girebilir mi?","Tapu kayıtları, kredi sözleşmesi ve dönüşüm işlemleri birlikte değerlendirilmelidir."},
{"Mirasçılar dönüşümde ne yapmalı?","Mirasçılık ve tapu kayıtları netleştirilmeli, temsil ve karar işlemleri için hukuki destek alınmalıdır."},
{"Bodrumda su neden oluşur?","Yeraltı suyu, drenaj eksikliği, tesisat kaçağı veya yalıtım sorunları araştırılmalıdır."},
{"Drenaj ne işe yarar?","Yapı çevresindeki suyun kontrollü biçimde uzaklaştırılmasına yardımcı olur."},
{"Radye temel nedir?","Yapı yüklerini geniş bir temel plağı üzerinden zemine aktaran temel sistemidir."},
{"Perde beton nedir?","Taşıyıcı sistemde yatay ve düşey yüklerin karşılanmasına katkı sağlayan betonarme duvar elemanıdır."},
{"Isı köprüsü nedir?","Yapı kabuğunda ısının daha kolay geçtiği bölgedir."},
{"Çatı yalıtımı neden yapılır?","Isı kaybını ve su girişini azaltmak için uygun çatı katmanları tasarlanır."},
{"Yangın merdiveni neden gerekir?","Yangın sırasında güvenli tahliyeye yardımcı olur. Gereklilikleri yapı özelliklerine ve mevzuata bağlıdır."},
{"Otopark sayısı nasıl belirlenir?","Yapının kullanım türü, proje özellikleri ve geçerli otopark mevzuatı birlikte değerlendirilir."},
{"Malzeme değişikliği yapılabilir mi?","Değişiklikler sözleşme, teknik şartname ve gerekli onaylar çerçevesinde değerlendirilmelidir."},
{"Şantiye güvenliğinden kim sorumludur?","İşveren ve ilgili görev sahiplerinin sorumlulukları yürürlükteki iş sağlığı ve güvenliği kurallarına göre belirlenir."},
{"Sözleşme ekleri neden önemlidir?","Teknik şartname, proje ve paylaşım çizelgesi gibi ekler tarafların yükümlülüklerini somutlaştırır."},
{"Vekalet verirken nelere dikkat edilmeli?","Yetkilerin kapsamı ve süresi incelenmeli, gereksiz geniş yetkilerden kaçınılmalıdır."},
{"Kat irtifakı nedir?","Yapılacak veya yapılmakta olan binadaki bağımsız bölümlere ilişkin arsa payına bağlı bir haktır."},
{"Kat mülkiyeti nedir?","Tamamlanmış yapının bağımsız bölümleri üzerinde kurulan mülkiyet hakkıdır."},
{"Tapu takyidatı nedir?","Taşınmaz üzerindeki ipotek, haciz, şerh ve diğer kayıtları ifade eder."},
{"Arsa payı nasıl belirlenir?","Bağımsız bölümlerin değerleriyle orantılı olarak belirlenir."},
{"Teknik şartname nedir?","Malzeme, işçilik ve uygulama özelliklerini tanımlayan belgedir."},
{"Hakediş nedir?","Gerçekleştirilen işlerin sözleşmeye göre hesaplanan bedelidir."},
{"Mücbir sebep nedir?","Tarafların kontrolü dışındaki olayların sözleşmeye etkisi, olayın niteliğine ve hukuki koşullara göre değerlendirilir."},
{"Gecikme cezası nedir?","Sözleşmede belirlenen gecikme halinde uygulanabilecek yaptırımdır."},
{"Teslim tutanağı neden düzenlenir?","Teslim tarihini, durumu ve varsa eksikleri belgelemek için düzenlenir."},
{"Ayıplı imalat nedir?","Sözleşmeye veya gerekli teknik özelliklere uygun olmayan imalattır."},
{"Ortak alanlar nelerdir?","Merdiven, giriş ve ortak tesisat gibi ortak kullanıma ayrılan alanlardır."},
{"Yönetim planı nedir?","Ana taşınmazın yönetim ve kullanım esaslarını düzenleyen belgedir."},
{"Aidat nasıl belirlenir?","Ortak giderler yönetim planı ve ilgili mevzuat çerçevesinde paylaştırılır."},
{"Şerefiye nedir?","Kat, cephe ve konum gibi özelliklerden doğan değer farkıdır."},
{"Bağımsız bölüm numarası değişebilir mi?","Onaylı proje ve tapu işlemleri kapsamında değişiklik mümkün olabilir."},
{"Proje tadilatı nedir?","Onaylı projede gerekli izinlerle yapılan değişikliktir."},
{"Aplikasyon nedir?","Projedeki konumların arazi üzerinde işaretlenmesidir."},
{"Hafriyat nedir?","Kazı ve çıkan malzemenin taşınması işlemleridir."},
{"İksa nedir?","Kazı çevresindeki zemini desteklemek için kullanılan sistemdir."},
{"Grobeton nedir?","Temel altında düzgün ve temiz çalışma yüzeyi oluşturabilen düşük dayanımlı beton tabakasıdır."},
{"Beton kürü nedir?","Betonun dayanım gelişimi için uygun nem ve sıcaklık koşullarının korunmasıdır."},
{"Kalıp ne işe yarar?","Taze betona tasarlanan şekli verir ve yeterli dayanım oluşana kadar destekler."},
{"Mekanik tesisat neleri kapsar?","Su, ısıtma, havalandırma ve benzeri bina sistemlerini kapsar."},
{"Topraklama neden yapılır?","Elektrik tesisatında güvenliğe katkı sağlamak için yapılır."},
{"Kaçak akım rölesi ne işe yarar?","Belirli kaçak akımları algılayarak elektrik devresini keser."},
{"Mantolama nedir?","Bina dış kabuğuna uygulanan ısı yalıtım sistemidir."},
{"Yoğuşma neden oluşur?","Nemli havanın yeterince soğuk yüzeyle karşılaşması sonucu oluşabilir."},
{"Asansör kontrolü neden yapılır?","Asansörün güvenli çalışmasının değerlendirilmesi için yapılır."}};
    private String norm(String s){return java.text.Normalizer.normalize(s.toLowerCase(new java.util.Locale("tr","TR")),java.text.Normalizer.Form.NFD).replaceAll("\\p{M}","").replace('ı','i').replaceAll("[^a-z0-9 ]"," ").trim();}
    private void localSpeak(String s){lastAnswer=s;paused=false;answerView.setText(s);if(!emel.speak(s))status.setText("Dinliyorum • Ses kaydı bulunamadı");}
    private void localResult(String raw){
        String q=norm(raw).replaceAll(" +"," ");
        q=q.replaceAll("\\bdirenci\\b","drenaj").replaceAll("\\b(hakeris|hak edis|hakediş)\\b","hakedis").replaceAll("\\bzemin eti\\b","zemin etudu").replaceAll("\\bmantalama\\b","mantolama").replaceAll("\\b(robeton|girobeton|gro beton)\\b","grobeton").replaceAll("\\bfisik koprusu\\b","isi koprusu");
        status.setText("Algılandı: "+raw);
        if(q.matches("(yakut )?(dur+|sus+|suz|sus sus|dur dur)( lutfen)?")){emel.pause();paused=true;status.setText("Duraklatıldı");return;}
        if(q.matches("(yakut )?(devam ?et|devam|devam edin|de vam et)( lutfen)?")){if(paused)emel.resume();paused=false;status.setText("Dinliyorum");return;}
        if(q.equals("yakut")||q.equals("konus")||q.equals("merhaba")||q.equals("yakut merhaba")){localSpeak("Sizi dinliyorum.");return;}
        q=q.replaceFirst("^yakut +","");
        if(q.isEmpty())return;
        String echo=norm(lastAnswer);
        if(q.length()>=5 && echo.contains(q))return;
        java.util.Set<String> echoWords=new java.util.HashSet<>(java.util.Arrays.asList(echo.split(" +")));
        int echoHits=0, echoTotal=0;
        for(String w:q.split(" +"))if(w.length()>3){echoTotal++;if(echoWords.contains(w))echoHits++;}
        if(echoTotal>=2 && echoHits*4>=echoTotal*3)return;
        if(q.equals("perde duvar nedir"))q="perde beton nedir";
        String result=matchQuestion(q);
        if(result!=null){localSpeak(result);return;}
        // Unknown ambient speech must not start an audible feedback loop or replace paused audio.
        status.setText(paused ? "Duraklatıldı • Devam et bekleniyor" : "Dinliyorum • Eşleşme bulunamadı: "+raw);
    }
    private static final java.util.Set<String> QUESTION_WORDS=new java.util.HashSet<>(java.util.Arrays.asList("nedir","neden","nasil","ne","ise","yarar","yapilir","nelerdir","belirlenir","olmali","edilmeli","gerekir","mi","mu","icin","bilgi","ver","anlat","lutfen","bana","hakkinda","bir","ve"));
    private String topic(String q){
        StringBuilder b=new StringBuilder();
        for(String w:q.split(" +"))if(!QUESTION_WORDS.contains(w)&&!w.isEmpty()){if(b.length()>0)b.append(' ');b.append(w);}
        return b.toString();
    }
    private int editDistance(String a,String b){
        int[] d=new int[b.length()+1];
        for(int j=0;j<d.length;j++)d[j]=j;
        for(int i=1;i<=a.length();i++){int prev=d[0];d[0]=i;for(int j=1;j<d.length;j++){int old=d[j];d[j]=Math.min(Math.min(d[j]+1,d[j-1]+1),prev+(a.charAt(i-1)==b.charAt(j-1)?0:1));prev=old;}}
        return d[b.length()];
    }
    private String matchQuestion(String q){
        String t=topic(q);
        if(t.isEmpty())return null;
        double best=0,second=0;String answer=null;
        for(String[] item:faq){
            String k=norm(item[0]),u=topic(k);
            if(k.equals(q))return item[1];
            if(u.isEmpty())continue;
            double score=1.0-(double)editDistance(t,u)/Math.max(t.length(),u.length());
            if(score>best){second=best;best=score;answer=item[1];}else if(score>second)second=score;
        }
        return best>=0.80 && best-second>=0.12 && (t.length()>=5 || best==1.0)?answer:null;
    }
    private void localStart(){if(!foreground||speechId!=-1||permissionId!=-1)return;startNative(++nativeSeq,null);}

    private WebView webView;
    private final ExecutorService speechWorker = Executors.newSingleThreadExecutor();
    private volatile int speechId = -1;
    private volatile boolean foreground = true;
    private OnlineRecognizer engine;
    private int permissionId = -1;
    private JavaScriptReplyProxy permissionReply;

    private void sendSpeech(JavaScriptReplyProxy reply, int id, String type, String value, boolean fin) {
        runOnUiThread(() -> {
            if(reply==null){
                if(status==null)return;
                if(type.equals("result")&&fin)localResult(value);
                else if(type.equals("result"))status.setText("Duyulan: "+value);
                else if(type.equals("start"))status.setText("Dinliyorum");
                else if(type.equals("error"))status.setText("Mikrofon hatası: "+value+" • Dinle düğmesiyle tekrar deneyin");
                else if(type.equals("end")&&speechId==id)speechId=-1;
                return;
            }
            try {
                JSONObject m = new JSONObject();
                m.put("id", id); m.put("type", type);
                m.put("text", value); m.put("final", fin);
                reply.postMessage(m.toString());
            } catch (Exception e) { android.util.Log.w("YakutSpeech","Reply failed: "+type,e); }
        });
    }

    private void startNative(int id, JavaScriptReplyProxy reply) {
        if (!foreground) { sendSpeech(reply,id,"end","",false); return; }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            permissionId=id; permissionReply=reply;
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO},101);
            return;
        }
        speechId=id;
        speechWorker.execute(() -> {
            AudioRecord mic=null;
            AcousticEchoCanceler aec=null;
            android.media.audiofx.NoiseSuppressor ns=null;
            OnlineStream stream=null;
            try {
                if (speechId!=id || !foreground) return;
                if (engine==null) {
                    OnlineRecognizerConfig cfg=new OnlineRecognizerConfig();
                    OnlineModelConfig model=cfg.getModelConfig();
                    model.getTransducer().setEncoder("seda/encoder.int8.onnx");
                    model.getTransducer().setDecoder("seda/decoder.onnx");
                    model.getTransducer().setJoiner("seda/joiner.int8.onnx");
                    model.setTokens("seda/tokens.txt");
                    model.setNumThreads(2);
                    cfg.getEndpointConfig().getRule2().setMinTrailingSilence(0.25f);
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
                if(android.media.audiofx.NoiseSuppressor.isAvailable()) {
                    ns=android.media.audiofx.NoiseSuppressor.create(mic.getAudioSessionId());
                    if(ns!=null)ns.setEnabled(true);
                }
                stream=engine.createStream("");
                if(mic.getState()!=AudioRecord.STATE_INITIALIZED)throw new IllegalStateException("microphone init");
                mic.startRecording();
                if(mic.getRecordingState()!=AudioRecord.RECORDSTATE_RECORDING)throw new IllegalStateException("microphone start");
                sendSpeech(reply,id,"start","",false);
                short[] pcm=new short[320];
                String last="";
                long lastChange=android.os.SystemClock.elapsedRealtime();
                while(speechId==id && foreground) {
                    int n=mic.read(pcm,0,pcm.length);
                    if(n<=0) throw new IllegalStateException("microphone read");
                    float[] samples=new float[n];
                    for(int i=0;i<n;i++) samples[i]=pcm[i]/32768f;
                    stream.acceptWaveform(samples,16000);
                    while(engine.isReady(stream)) engine.decode(stream);
                    String value=engine.getResult(stream).getText().trim();
                    long now=android.os.SystemClock.elapsedRealtime();
                    if(!value.equals(last))lastChange=now;
                    boolean endpoint=engine.isEndpoint(stream)||(!value.isEmpty() && now-lastChange>1100);
                    if(!value.isEmpty() && (!value.equals(last)||endpoint)) {
                        if(last.isEmpty()) sendSpeech(reply,id,"speechstart","",false);
                        if(endpoint) android.util.Log.i("YakutSpeech","Final: "+value);
                        String normalized=norm(value).replaceAll(" +"," ");
                        java.util.regex.Matcher control=java.util.regex.Pattern.compile("(?:^|\\s)(sus+|suz|suss|dur+|devam ?et|devam edin|de vam et)(?:\\s+lutfen)?$").matcher(normalized);
                        if(control.find()) {
                            String command=control.group(1).startsWith("dur")?"dur":(control.group(1).startsWith("sus")||control.group(1).equals("suz"))?"sus":"devam et";
                            sendSpeech(reply,id,"result",command,true);
                            sendSpeech(reply,id,"speechend","",false);
                            android.util.Log.i("YakutSpeech","Priority control: "+control.group(1));
                            engine.reset(stream);
                            last="";
                            lastChange=now;
                            continue;
                        }
                        sendSpeech(reply,id,"result",value,endpoint);
                        last=value;
                    }
                    if(endpoint) {
                        if(!last.isEmpty()) sendSpeech(reply,id,"speechend","",false);
                        engine.reset(stream); last="";
                    }
                }
            } catch(Throwable e) {
                android.util.Log.e("YakutSpeech","Native recognition failed",e);
                sendSpeech(reply,id,"error","audio-capture",false);
            } finally {
                if(mic!=null){try{mic.stop();}catch(Exception ignored){} mic.release();}
                if(aec!=null)aec.release();
                if(ns!=null)ns.release();
                if(stream!=null)stream.release();
                sendSpeech(reply,id,"end","",false);
            }
        });
    }

    private PermissionRequest pendingRequest;
    private AudioManager audioManager;
    private int previousAudioMode;
    private boolean audioModeChanged = false;

    private static final String HOST =
        "xn--kentseldnm-lcb7ea99k.com.tr";

    private boolean trusted(Uri uri) {
        return "https".equalsIgnoreCase(uri.getScheme())
            && (HOST.equalsIgnoreCase(uri.getHost())
            || ("www." + HOST).equalsIgnoreCase(uri.getHost()));
    }

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        audioManager=(AudioManager)getSystemService(AUDIO_SERVICE);
        setVolumeControlStream(AudioManager.STREAM_MUSIC);

        getWindow().setFlags(
            WindowManager.LayoutParams.FLAG_FULLSCREEN,
            WindowManager.LayoutParams.FLAG_FULLSCREEN
        );

        getWindow().addFlags(
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        );

        emel=new EmelPlayer(this);
        android.widget.LinearLayout root=new android.widget.LinearLayout(this);
        root.setOrientation(android.widget.LinearLayout.VERTICAL);
        root.setPadding(32,48,32,32);
        root.setBackgroundColor(0xfff4f7fb);
        android.widget.TextView title=new android.widget.TextView(this);
        title.setText("KUMTAŞ İNŞAAT\nYakut • Dijital Asistan");title.setTextSize(25);title.setTextColor(0xff173b70);root.addView(title);
        status=new android.widget.TextView(this);status.setTextSize(16);root.addView(status);
        answerView=new android.widget.TextView(this);answerView.setTextSize(20);root.addView(answerView);
        android.widget.Button listen=new android.widget.Button(this);listen.setText("Dinle");listen.setOnClickListener(v->localStart());root.addView(listen);
        android.widget.Button stop=new android.widget.Button(this);stop.setText("Sus");stop.setOnClickListener(v->localResult("sus"));root.addView(stop);
        android.widget.Button resume=new android.widget.Button(this);resume.setText("Devam et");resume.setOnClickListener(v->localResult("devam et"));root.addView(resume);
        setContentView(root);
        localSpeak("Merhaba, hoş geldiniz. Ben Kumtaş İnşaat dijital asistanınız Yakut. Sizin için ne yapabilirim?");
        // Listening starts in onResume after permission/lifecycle settles.
    }

    private void enableNormalAudioMode() {
        if (audioManager != null && !audioModeChanged) {
            try {
                previousAudioMode = audioManager.getMode();

                audioManager.setMode(
                    AudioManager.MODE_NORMAL
                );

                audioModeChanged = true;
            } catch (Exception ignored) {}
        }
    }

    private void restoreAudioMode() {
        if (audioManager != null && audioModeChanged) {
            try {
                audioManager.setMode(previousAudioMode);
            } catch (Exception ignored) {}

            audioModeChanged = false;
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        foreground=true;
        enableNormalAudioMode();
        if(status!=null)localStart();
    }

    @Override
    protected void onPause() {
        foreground=false;
        speechId=-1;
        restoreAudioMode();
        super.onPause();
    }

    @Override
    public void onRequestPermissionsResult(
        int requestCode, String[] permissions,
        int[] grantResults) {

        super.onRequestPermissionsResult(
            requestCode, permissions, grantResults);

        if(requestCode==101 && permissionId!=-1) {
            JavaScriptReplyProxy reply=permissionReply;
            int id=permissionId;
            permissionReply=null; permissionId=-1;
            if(grantResults.length>0 && grantResults[0]==PackageManager.PERMISSION_GRANTED)startNative(id,reply);
            else {sendSpeech(reply,id,"error","not-allowed",false);sendSpeech(reply,id,"end","",false);}
        }
        if (requestCode == 100 && pendingRequest != null) {

            if (grantResults.length > 0
                && grantResults[0]
                == PackageManager.PERMISSION_GRANTED) {

                pendingRequest.grant(new String[]{
                    PermissionRequest.RESOURCE_AUDIO_CAPTURE
                });

            } else {
                pendingRequest.deny();
            }

            pendingRequest = null;
        }
    }

    @Override
    public void onBackPressed() {
        if (webView!=null && webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onDestroy() {
        foreground=false; speechId=-1;
        if(emel!=null)emel.stop();
        speechWorker.execute(()->{if(engine!=null)engine.release();});
        speechWorker.shutdown();
        restoreAudioMode();

        if (webView != null) {
            webView.removeJavascriptInterface(
                "KumtasNativeBridge"
            );
            webView.stopLoading();
            webView.destroy();
        }

        super.onDestroy();
    }
}
