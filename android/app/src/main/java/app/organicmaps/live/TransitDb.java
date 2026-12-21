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
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;

/**
 * Timetable databases (stops, stop times and route shapes), one per region, built weekly by the "Transit data" GitHub
 * workflow from the operators' GTFS Schedules. Each is downloaded on first use and refreshed weekly.
 */
final class TransitDb
{
  private static final String TAG = TransitDb.class.getSimpleName();
  private static final String BASE_URL = "https://github.com/shaun-dalco/organicmaps/releases/download/transit-data/";
  private static final long MAX_AGE_MS = TimeUnit.DAYS.toMillis(7);

  enum Region
  {
    /** Transport Victoria: Melbourne metro trains and Yarra Trams. */
    MELBOURNE("transit.sqlite", "Australia/Melbourne"),
    /** Translink South East Queensland: Queensland Rail City network and G:link trams. */
    SEQ("transit-seq.sqlite", "Australia/Brisbane");

    final String fileName;
    final TimeZone timeZone;

    Region(String fileName, String timeZone)
    {
      this.fileName = fileName;
      this.timeZone = TimeZone.getTimeZone(timeZone);
    }
  }

  static final class Route
  {
    String shortName = "";
    String longName = "";
    int color;
  }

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
  private static final Map<Region, SQLiteDatabase> sDbs = new EnumMap<>(Region.class);
  private static final Map<Region, Map<String, Route>> sRoutes = new EnumMap<>(Region.class);
  private static final Map<Region, Long> sLastFailure = new EnumMap<>(Region.class);
  private static final long RETRY_MS = TimeUnit.MINUTES.toMillis(10);

  private TransitDb() {}

  @NonNull
  private static File dbFile(@NonNull Context context, @NonNull Region region)
  {
    return new File(new File(context.getFilesDir(), "live"), region.fileName);
  }

  /** Opens the database, downloading it if missing or stale. Returns null if it is unavailable. */
  @WorkerThread
  @Nullable
  private static SQLiteDatabase open(@NonNull Context context, @NonNull Region region)
  {
    synchronized (sLock)
    {
      SQLiteDatabase db = sDbs.get(region);
      final File file = dbFile(context, region);
      final boolean stale = !file.exists() || System.currentTimeMillis() - file.lastModified() > MAX_AGE_MS;
      final Long failed = sLastFailure.get(region);
      if (stale && (failed == null || System.currentTimeMillis() - failed > RETRY_MS))
      {
        try
        {
          download(BASE_URL + region.fileName + ".gz", file);
          if (db != null)
          {
            db.close();
            db = null;
            sDbs.remove(region);
            sRoutes.remove(region);
          }
        }
        catch (IOException e)
        {
          sLastFailure.put(region, System.currentTimeMillis());
          Logger.w(TAG, "Timetable download failed", e);
        }
      }
      if (db == null && file.exists())
      {
        try
        {
          db = SQLiteDatabase.openDatabase(file.getPath(), null, SQLiteDatabase.OPEN_READONLY);
          sDbs.put(region, db);
        }
        catch (Exception e)
        {
          Logger.w(TAG, "Can't open timetable", e);
          // A broken download: remove it so the next call fetches it again.
          // noinspection ResultOfMethodCallIgnored
          file.delete();
        }
      }
      return db;
    }
  }

  private static void download(@NonNull String url, @NonNull File target) throws IOException
  {
    final File dir = target.getParentFile();
    if (dir != null && !dir.exists() && !dir.mkdirs())
      throw new IOException("Can't create " + dir);
    final File tmp = new File(target.getPath() + ".part");
    final HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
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
  static Trip loadTrip(@NonNull Context context, @NonNull Region region, @NonNull String tripId)
  {
    final SQLiteDatabase db = open(context, region);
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

  /** Route names and colours of a region, keyed by route_id; empty if the timetable is unavailable. */
  @WorkerThread
  @NonNull
  static Map<String, Route> routes(@NonNull Context context, @NonNull Region region)
  {
    final SQLiteDatabase db = open(context, region);
    synchronized (sLock)
    {
      Map<String, Route> routes = sRoutes.get(region);
      if (routes != null)
        return routes;
      routes = new HashMap<>();
      if (db != null)
      {
        try (Cursor c = db.rawQuery("SELECT route_id, short_name, long_name, color FROM routes", null))
        {
          while (c.moveToNext())
          {
            final Route route = new Route();
            route.shortName = nonNull(c.getString(1));
            route.longName = nonNull(c.getString(2));
            route.color = parseColor(c.getString(3));
            routes.put(c.getString(0), route);
          }
        }
        catch (Exception e)
        {
          Logger.w(TAG, "Route lookup failed", e);
        }
        sRoutes.put(region, routes);
      }
      return routes;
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
