package app.organicmaps.live;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.WorkerThread;
import app.organicmaps.sdk.util.log.Logger;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;

/**
 * Timetable database for Melbourne trains and trams (stops, stop times and route shapes), built weekly by the
 * "Transit data" GitHub workflow from Transport Victoria's GTFS Schedule. Downloaded on first use and refreshed weekly.
 */
final class TransitDb
{
  private static final String TAG = TransitDb.class.getSimpleName();
  private static final String URL =
      "https://github.com/shaun-dalco/organicmaps/releases/download/transit-data/transit.sqlite.gz";
  private static final long MAX_AGE_MS = TimeUnit.DAYS.toMillis(7);

  static final class Stop
  {
    String stopId;
    String name;
    String platform;
    double lat;
    double lon;
    int sequence;
    /** Seconds after the trip's service-day midnight. */
    int arrival;
    int departure;
  }

  static final class Trip
  {
    String tripId;
    String routeId;
    String routeShortName = "";
    String routeLongName = "";
    String headsign = "";
    int routeColor;
    final List<Stop> stops = new ArrayList<>();
    /** Route shape as lat, lon pairs. */
    double[] shape = new double[0];
  }

  private static final Object sLock = new Object();
  @Nullable
  private static SQLiteDatabase sDb;

  private TransitDb() {}

  @NonNull
  private static File dbFile(@NonNull Context context)
  {
    return new File(new File(context.getFilesDir(), "live"), "transit.sqlite");
  }

  /** Opens the database, downloading it if missing or stale. Returns null if it is unavailable. */
  @WorkerThread
  @Nullable
  private static SQLiteDatabase open(@NonNull Context context)
  {
    synchronized (sLock)
    {
      final File file = dbFile(context);
      final boolean stale = !file.exists() || System.currentTimeMillis() - file.lastModified() > MAX_AGE_MS;
      if (stale)
      {
        try
        {
          download(file);
          if (sDb != null)
          {
            sDb.close();
            sDb = null;
          }
        }
        catch (IOException e)
        {
          Logger.w(TAG, "Timetable download failed", e);
        }
      }
      if (sDb == null && file.exists())
      {
        try
        {
          sDb = SQLiteDatabase.openDatabase(file.getPath(), null, SQLiteDatabase.OPEN_READONLY);
        }
        catch (Exception e)
        {
          Logger.w(TAG, "Can't open timetable", e);
          // A broken download: remove it so the next call fetches it again.
          // noinspection ResultOfMethodCallIgnored
          file.delete();
        }
      }
      return sDb;
    }
  }

  private static void download(@NonNull File target) throws IOException
  {
    final File dir = target.getParentFile();
    if (dir != null && !dir.exists() && !dir.mkdirs())
      throw new IOException("Can't create " + dir);
    final File tmp = new File(target.getPath() + ".part");
    final HttpURLConnection conn = (HttpURLConnection) new URL(URL).openConnection();
    try
    {
      conn.setConnectTimeout(20_000);
      conn.setReadTimeout(60_000);
      conn.setInstanceFollowRedirects(true);
      if (conn.getResponseCode() != HttpURLConnection.HTTP_OK)
        throw new IOException("HTTP " + conn.getResponseCode());
      try (InputStream in = new GZIPInputStream(conn.getInputStream()); OutputStream out = new FileOutputStream(tmp))
      {
        final byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = in.read(buf)) != -1)
          out.write(buf, 0, n);
      }
    }
    finally
    {
      conn.disconnect();
    }
    if (!tmp.renameTo(target))
      throw new IOException("Can't move timetable into place");
  }

  @WorkerThread
  @Nullable
  static Trip loadTrip(@NonNull Context context, @NonNull String tripId)
  {
    final SQLiteDatabase db = open(context);
    if (db == null)
      return null;
    synchronized (sLock)
    {
      try (Cursor c = db.rawQuery("SELECT t.route_id, t.headsign, p.stops, p.seqs, tm.times, t.start, s.points, "
                                      + "r.short_name, r.long_name, r.color FROM trips t "
                                      + "JOIN patterns p ON p.id = t.pattern JOIN timings tm ON tm.id = t.timing "
                                      + "LEFT JOIN shapes s ON s.id = t.shape LEFT JOIN routes r ON r.route_id = t.route_id "
                                      + "WHERE t.trip_id = ?",
                                  new String[] {tripId}))
      {
        if (!c.moveToFirst())
          return null;
        final Trip trip = new Trip();
        trip.tripId = tripId;
        trip.routeId = c.getString(0);
        trip.headsign = nonNull(c.getString(1));
        final long[] stopIds = varints(c.getBlob(2));
        final byte[] seqBlob = c.getBlob(3);
        final long[] seqs = seqBlob == null || seqBlob.length == 0 ? null : varints(seqBlob);
        final long[] times = varints(c.getBlob(4));
        int t = c.getInt(5);
        trip.shape = decodeShape(c.isNull(6) ? null : c.getBlob(6));
        trip.routeShortName = nonNull(c.getString(7));
        trip.routeLongName = nonNull(c.getString(8));
        trip.routeColor = parseColor(c.getString(9));
        for (int i = 0; i < stopIds.length; ++i)
        {
          final Stop s = new Stop();
          s.sequence = seqs == null ? i + 1 : (int) seqs[i];
          t += (int) times[2 * i];
          s.arrival = t;
          t += (int) times[2 * i + 1];
          s.departure = t;
          trip.stops.add(s);
          fillStop(db, (int) stopIds[i], s);
        }
        return trip;
      }
      catch (Exception e)
      {
        Logger.w(TAG, "Trip lookup failed for " + tripId, e);
        return null;
      }
    }
  }

  private static void fillStop(@NonNull SQLiteDatabase db, int id, @NonNull Stop s)
  {
    try (Cursor c = db.rawQuery("SELECT stop_id, name, platform, lat, lon FROM stops WHERE id = ?",
                                new String[] {Integer.toString(id)}))
    {
      if (!c.moveToFirst())
        return;
      s.stopId = c.getString(0);
      s.name = nonNull(c.getString(1));
      s.platform = nonNull(c.getString(2));
      s.lat = c.getDouble(3);
      s.lon = c.getDouble(4);
    }
  }

  @NonNull
  private static String nonNull(@Nullable String s)
  {
    return s == null ? "" : s;
  }

  private static int parseColor(@Nullable String hex)
  {
    try
    {
      if (hex != null && hex.length() == 6)
        return 0xFF000000 | Integer.parseInt(hex, 16);
    }
    catch (NumberFormatException ignored)
    {}
    return 0;
  }

  @NonNull
  static long[] varints(@Nullable byte[] data)
  {
    if (data == null)
      return new long[0];
    long[] out = new long[data.length];
    int count = 0;
    long value = 0;
    int shift = 0;
    for (byte b : data)
    {
      value |= (long) (b & 0x7F) << shift;
      if ((b & 0x80) != 0)
      {
        shift += 7;
        continue;
      }
      out[count++] = value;
      value = 0;
      shift = 0;
    }
    final long[] result = new long[count];
    System.arraycopy(out, 0, result, 0, count);
    return result;
  }

  @NonNull
  static double[] decodeShape(@Nullable byte[] blob)
  {
    final long[] v = varints(blob);
    final double[] out = new double[v.length - v.length % 2];
    long lat = 0;
    long lon = 0;
    for (int i = 0; i + 1 < v.length; i += 2)
    {
      lat += (v[i] >>> 1) ^ -(v[i] & 1);
      lon += (v[i + 1] >>> 1) ^ -(v[i + 1] & 1);
      out[i] = lat / 1e5;
      out[i + 1] = lon / 1e5;
    }
    return out;
  }
}
