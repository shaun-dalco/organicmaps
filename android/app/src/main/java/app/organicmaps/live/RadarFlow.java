package app.organicmaps.live;

import androidx.annotation.NonNull;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Estimates how the rain is moving by block matching two radar frames, giving a smooth motion field used to slide
 * radar images between frames and to extrapolate a short forecast.
 */
final class RadarFlow
{
  private static final int BLOCK = 16;
  private static final int SEARCH = 12;
  private static final int MIN_BLOCK_SUM = 16 * 16 * 25;

  /** Motion samples: mercator x, y and velocity (mercator units per second). */
  private final double[] mX;
  private final double[] mY;
  private final double[] mVx;
  private final double[] mVy;
  private final double mMedianVx;
  private final double mMedianVy;
  private final double mSigma2;

  static final RadarFlow NONE = new RadarFlow(new ArrayList<>(), 1);

  private RadarFlow(@NonNull List<double[]> samples, double sigma)
  {
    final int n = samples.size();
    mX = new double[n];
    mY = new double[n];
    mVx = new double[n];
    mVy = new double[n];
    for (int i = 0; i < n; ++i)
    {
      final double[] s = samples.get(i);
      mX[i] = s[0];
      mY[i] = s[1];
      mVx[i] = s[2];
      mVy[i] = s[3];
    }
    mMedianVx = median(mVx);
    mMedianVy = median(mVy);
    mSigma2 = sigma * sigma;
  }

  boolean isEmpty()
  {
    return mX.length == 0;
  }

  /**
   * @param tiles tile keys as {z, x, y}
   * @param older intensity grids of the older frame, same order
   * @param newer intensity grids of the newer frame
   */
  @NonNull
  static RadarFlow compute(@NonNull List<int[]> tiles, @NonNull List<byte[]> older, @NonNull List<byte[]> newer,
                           double dtSeconds)
  {
    final List<double[]> samples = new ArrayList<>();
    final int g = RadarColors.GRID;
    double sigma = 1;
    for (int t = 0; t < tiles.size(); ++t)
    {
      final int[] key = tiles.get(t);
      final byte[] a = older.get(t);
      final byte[] b = newer.get(t);
      final int n = 1 << key[0];
      final double span = 360.0 / n;
      final double unitsPerCell = span / g;
      sigma = 2.5 * BLOCK * unitsPerCell;
      for (int by = 0; by + BLOCK <= g; by += BLOCK)
      {
        for (int bx = 0; bx + BLOCK <= g; bx += BLOCK)
        {
          if (blockSum(b, bx, by) < MIN_BLOCK_SUM)
            continue;
          int bestDx = 0;
          int bestDy = 0;
          long best = Long.MAX_VALUE;
          for (int dy = -SEARCH; dy <= SEARCH; ++dy)
          {
            final int sy = by - dy;
            if (sy < 0 || sy + BLOCK > g)
              continue;
            for (int dx = -SEARCH; dx <= SEARCH; ++dx)
            {
              final int sx = bx - dx;
              if (sx < 0 || sx + BLOCK > g)
                continue;
              final long sad = sad(b, bx, by, a, sx, sy, best);
              // Prefer the smaller move on ties so noise doesn't invent motion.
              if (sad < best || (sad == best && dx * dx + dy * dy < bestDx * bestDx + bestDy * bestDy))
              {
                best = sad;
                bestDx = dx;
                bestDy = dy;
              }
            }
          }
          final double cx = key[1] * span - 180 + (bx + BLOCK / 2.0) * unitsPerCell;
          final double cy = 180 - key[2] * span - (by + BLOCK / 2.0) * unitsPerCell;
          samples.add(new double[] {cx, cy, bestDx * unitsPerCell / dtSeconds, -bestDy * unitsPerCell / dtSeconds});
        }
      }
    }
    if (samples.isEmpty())
      return NONE;
    // Drop outliers: vectors far from the median motion are usually mismatches.
    final double[] vx = new double[samples.size()];
    final double[] vy = new double[samples.size()];
    for (int i = 0; i < samples.size(); ++i)
    {
      vx[i] = samples.get(i)[2];
      vy[i] = samples.get(i)[3];
    }
    final double mx = median(vx);
    final double my = median(vy);
    final double[] dev = new double[samples.size()];
    for (int i = 0; i < dev.length; ++i)
      dev[i] = Math.hypot(vx[i] - mx, vy[i] - my);
    final double limit = 3 * median(dev) + 1e-6;
    final List<double[]> kept = new ArrayList<>();
    for (int i = 0; i < samples.size(); ++i)
      if (dev[i] <= limit)
        kept.add(samples.get(i));
    return new RadarFlow(kept, sigma);
  }

  private static long blockSum(byte[] img, int bx, int by)
  {
    final int g = RadarColors.GRID;
    long s = 0;
    for (int y = by; y < by + BLOCK; ++y)
      for (int x = bx; x < bx + BLOCK; ++x)
        s += img[y * g + x] & 0xFF;
    return s;
  }

  private static long sad(byte[] b, int bx, int by, byte[] a, int ax, int ay, long limit)
  {
    final int g = RadarColors.GRID;
    long s = 0;
    for (int y = 0; y < BLOCK; ++y)
    {
      final int rb = (by + y) * g + bx;
      final int ra = (ay + y) * g + ax;
      for (int x = 0; x < BLOCK; ++x)
        s += Math.abs((b[rb + x] & 0xFF) - (a[ra + x] & 0xFF));
      if (s > limit)
        return s;
    }
    return s;
  }

  private static double median(double[] v)
  {
    if (v.length == 0)
      return 0;
    final double[] c = Arrays.copyOf(v, v.length);
    Arrays.sort(c);
    return c[c.length / 2];
  }

  /** Writes the motion (mercator units per second) at (x, y) into out[0], out[1]. */
  void velocityAt(double x, double y, @NonNull double[] out)
  {
    // Gaussian-weighted average of nearby samples, leaning on the median motion where samples are sparse.
    double sw = 0.3;
    double sx = mMedianVx * sw;
    double sy = mMedianVy * sw;
    for (int i = 0; i < mX.length; ++i)
    {
      final double dx = mX[i] - x;
      final double dy = mY[i] - y;
      final double d2 = dx * dx + dy * dy;
      if (d2 > 9 * mSigma2)
        continue;
      final double w = Math.exp(-d2 / (2 * mSigma2));
      sw += w;
      sx += w * mVx[i];
      sy += w * mVy[i];
    }
    out[0] = sx / sw;
    out[1] = sy / sw;
  }
}
