package app.organicmaps.sdk.overlay;

import android.content.Context;
import android.content.SharedPreferences;
import androidx.annotation.MainThread;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import java.util.concurrent.CopyOnWriteArrayList;

/** On/off state of the live overlay layers (rain radar, trains and trams, planes) and their settings. */
public final class LiveLayers
{
  public enum Layer
  {
    RAIN_RADAR,
    TRANSIT,
    PLANES
  }

  public interface Listener
  {
    @MainThread
    void onLiveLayersChanged();
  }

  private static final String PREFS = "live_layers";
  private static final String KEY_TRANSPORT_VIC = "transport_vic_key";
  private static final CopyOnWriteArrayList<Listener> sListeners = new CopyOnWriteArrayList<>();

  private LiveLayers() {}

  @NonNull
  private static SharedPreferences prefs(@NonNull Context context)
  {
    return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
  }

  public static boolean isEnabled(@NonNull Context context, @NonNull Layer layer)
  {
    return prefs(context).getBoolean(layer.name(), false);
  }

  public static boolean isAnyEnabled(@NonNull Context context)
  {
    for (Layer layer : Layer.values())
      if (isEnabled(context, layer))
        return true;
    return false;
  }

  @MainThread
  public static void setEnabled(@NonNull Context context, @NonNull Layer layer, boolean enabled)
  {
    prefs(context).edit().putBoolean(layer.name(), enabled).apply();
    notifyListeners();
  }

  @Nullable
  public static String getTransportVicKey(@NonNull Context context)
  {
    final String key = prefs(context).getString(KEY_TRANSPORT_VIC, null);
    return key == null || key.trim().isEmpty() ? null : key.trim();
  }

  @MainThread
  public static void setTransportVicKey(@NonNull Context context, @Nullable String key)
  {
    prefs(context).edit().putString(KEY_TRANSPORT_VIC, key == null ? null : key.trim()).apply();
    notifyListeners();
  }

  public static void addListener(@NonNull Listener listener)
  {
    sListeners.addIfAbsent(listener);
  }

  public static void removeListener(@NonNull Listener listener)
  {
    sListeners.remove(listener);
  }

  private static void notifyListeners()
  {
    for (Listener l : sListeners)
      l.onLiveLayersChanged();
  }
}
