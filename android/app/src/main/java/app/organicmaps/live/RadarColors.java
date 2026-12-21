package app.organicmaps.live;

import android.graphics.Bitmap;
import android.graphics.Color;
import androidx.annotation.NonNull;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Recolours RainViewer's free "Universal Blue" radar tiles (pale greys and blues that vanish on a light map) into
 * the familiar Bureau of Meteorology style ramp, and extracts a rain intensity grid used to estimate motion.
 */
final class RadarColors
{
  /** Side of the intensity grid produced for each tile. */
  static final int GRID = 128;

  private static final float[] STOPS = {0.00f, 0.08f, 0.18f, 0.28f, 0.36f, 0.44f, 0.52f, 0.60f,
                                        0.66f, 0.72f, 0.78f, 0.84f, 0.90f, 0.95f, 1.00f};
  private static final int[] COLORS = {0xF5F5FF, 0xB4B4FF, 0x7878FF, 0x1414FF, 0x00D8C3, 0x009690, 0x006666, 0xFFFF00,
                                       0xFFC800, 0xFF9600, 0xFF6400, 0xFF0000, 0xC80000, 0x780000, 0x280000};
  private static final int SNOW = Color.argb(220, 0xE6, 0xD2, 0xFF);

  /** Source ARGB to recoloured ARGB, with the intensity (0-255) packed into a parallel cache. */
  private static final ConcurrentHashMap<Integer, Integer> sColorCache = new ConcurrentHashMap<>();
  private static final ConcurrentHashMap<Integer, Integer> sIntensityCache = new ConcurrentHashMap<>();

  static final class Result
  {
    final Bitmap bitmap;
    final byte[] intensity;

    Result(Bitmap bitmap, byte[] intensity)
    {
      this.bitmap = bitmap;
      this.intensity = intensity;
    }
  }

  private RadarColors() {}

  @NonNull
  static Result recolor(@NonNull Bitmap src)
  {
    final int w = src.getWidth();
    final int h = src.getHeight();
    final int[] px = new int[w * h];
    src.getPixels(px, 0, w, 0, 0, w, h);
    final int[] sum = new int[GRID * GRID];
    final int[] count = new int[GRID * GRID];
    for (int y = 0; y < h; ++y)
    {
      final int gy = y * GRID / h;
      for (int x = 0; x < w; ++x)
      {
        final int i = y * w + x;
        final int c = px[i];
        if (Color.alpha(c) == 0)
        {
          px[i] = 0;
          count[gy * GRID + x * GRID / w]++;
          continue;
        }
        Integer mapped = sColorCache.get(c);
        Integer level = sIntensityCache.get(c);
        if (mapped == null || level == null)
        {
          final float lvl = level(c);
          level = lvl < 0 ? 0 : Math.round(Math.min(1f, lvl) * 255);
          mapped = lvl < 0 ? SNOW : ramp(lvl, Color.alpha(c));
          sColorCache.put(c, mapped);
          sIntensityCache.put(c, lvl < 0 ? 50 : level);
          level = sIntensityCache.get(c);
        }
        px[i] = mapped;
        final int g = gy * GRID + x * GRID / w;
        sum[g] += level;
        count[g]++;
      }
    }
    final Bitmap out = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888);
    final byte[] grid = new byte[GRID * GRID];
    for (int i = 0; i < grid.length; ++i)
      grid[i] = (byte) (count[i] == 0 ? 0 : sum[i] / count[i]);
    return new Result(out, grid);
  }

  /** Rain intensity 0..1 for a Universal Blue colour, or -1 for snow. */
  static float level(int c)
  {
    final float[] hsv = new float[3];
    Color.colorToHSV(c, hsv);
    final float hue = hsv[0];
    final float sat = hsv[1];
    final float val = hsv[2];
    final int alpha = Color.alpha(c);
    // Translucent warm greys: drizzle, with intensity carried by the alpha.
    if (sat < 0.42f && hue >= 20 && hue <= 75)
      return 0.06f + 0.10f * alpha / 255f;
    // Very pale blues at full brightness: snow.
    if (hue >= 170 && hue <= 215 && val > 0.97f && sat < 0.55f)
      return -1;
    // The blue ramp: saturation rises first, then the blue darkens.
    if (hue >= 170 && hue <= 215)
    {
      final float p = sat < 0.99f ? clamp((sat - 0.43f) / 0.57f) * 0.25f
                                  : 0.25f + clamp((0.88f - val) / 0.47f) * 0.75f;
      return 0.16f + p * 0.42f;
    }
    // Heavy rain: yellow through orange to red, then magenta and white for hail-level returns.
    if (hue <= 75 && sat > 0.5f)
      return hue >= 56 ? 0.62f : 0.62f + (56 - hue) / 56f * 0.24f;
    if (hue >= 270 && sat > 0.3f)
      return 0.9f + clamp((360 - hue) / 90f) * 0.08f;
    if (sat < 0.15f && val > 0.9f)
      return 1f;
    return 0.3f;
  }

  private static float clamp(float v)
  {
    return Math.max(0, Math.min(1, v));
  }

  private static int ramp(float lvl, int srcAlpha)
  {
    int i = 1;
    while (i < STOPS.length - 1 && lvl > STOPS[i])
      ++i;
    final float t = clamp((lvl - STOPS[i - 1]) / (STOPS[i] - STOPS[i - 1]));
    final int a = COLORS[i - 1];
    final int b = COLORS[i];
    final int r = Math.round(((a >> 16) & 0xFF) * (1 - t) + ((b >> 16) & 0xFF) * t);
    final int g = Math.round(((a >> 8) & 0xFF) * (1 - t) + ((b >> 8) & 0xFF) * t);
    final int bl = Math.round((a & 0xFF) * (1 - t) + (b & 0xFF) * t);
    // Drizzle keeps some translucency so the lightest returns don't paint over the map.
    final int alpha = lvl < 0.16f ? Math.max(130, Math.min(230, srcAlpha + 80)) : 255;
    return Color.argb(alpha, r, g, bl);
  }
}
