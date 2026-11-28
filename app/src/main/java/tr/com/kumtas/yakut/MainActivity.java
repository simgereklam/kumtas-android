package tr.com.kumtas.yakut;
import android.app.Activity;
import android.os.Bundle;
import android.net.Uri;
import android.graphics.Color;
import android.widget.Toast;
import androidx.browser.customtabs.CustomTabsIntent;
import androidx.browser.customtabs.CustomTabColorSchemeParams;
public class MainActivity extends Activity {
 @Override public void onCreate(Bundle state) { super.onCreate(state);
 if(state != null) { finish(); return; }
 try { new CustomTabsIntent.Builder().setDefaultColorSchemeParams(new CustomTabColorSchemeParams.Builder().setToolbarColor(Color.rgb(13,31,49)).build()).setShowTitle(true).build().launchUrl(this, Uri.parse("https://xn--kentseldnm-lcb7ea99k.com.tr/")); }
 catch(Exception e) { Toast.makeText(this,"Uyumlu bir tarayıcı gerekli.",Toast.LENGTH_LONG).show(); }
 finish(); }
}
