package tr.com.kumtas.yakut;
import org.json.JSONObject;
import org.json.JSONArray;
import java.net.URL;
import java.net.HttpURLConnection;
import java.io.*;
import java.nio.charset.StandardCharsets;

final class YakutApi {
 private static final String BASE="https://kumtas-yakut-chat.simgereklam.workers.dev";
 static String ask(String question,String context,boolean research,JSONArray history) throws Exception {
  JSONObject body=new JSONObject().put("question",question).put("reference",context).put("research",research).put("history",history);
  HttpURLConnection c=(HttpURLConnection)new URL(BASE+"/chat").openConnection();
  try {
   c.setRequestMethod("POST");c.setConnectTimeout(5000);c.setReadTimeout(20000);
   c.setRequestProperty("Content-Type","application/json; charset=utf-8");c.setDoOutput(true);
   try(OutputStream out=c.getOutputStream()){out.write(body.toString().getBytes(StandardCharsets.UTF_8));}
   int code=c.getResponseCode();
   if(code==403)throw new IOException("API Android erişimine izin vermiyor (403)");
   InputStream stream=code>=400?c.getErrorStream():c.getInputStream();
   if(stream==null)throw new IOException("API HTTP "+code);
   ByteArrayOutputStream buf=new ByteArrayOutputStream();
   try(InputStream in=stream){byte[] b=new byte[4096];int n;while((n=in.read(b))!=-1){if(buf.size()+n>1048576)throw new IOException("Yanıt çok büyük");buf.write(b,0,n);}}
   String answer=new JSONObject(new String(buf.toByteArray(),StandardCharsets.UTF_8)).optString("answer");
   if(answer.isEmpty())throw new IOException("API HTTP "+code);
   return answer;
  }finally{c.disconnect();}
 }
}
