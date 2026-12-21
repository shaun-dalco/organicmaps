package app.organicmaps.live;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Minimal decoder for the vehicle positions in a GTFS-Realtime FeedMessage. Only the fields the map needs are read,
 * which avoids pulling protobuf into the app.
 */
final class GtfsRealtime
{
  static final class Vehicle
  {
    String id = "";
    String label = "";
    String tripId = "";
    String routeId = "";
    /** Service day, YYYYMMDD. */
    String startDate = "";
    /** -1 if unknown. */
    int currentStopSequence = -1;
    /** 0 incoming at, 1 stopped at, 2 in transit to; -1 if unknown. */
    int currentStatus = -1;
    double lat = Double.NaN;
    double lon = Double.NaN;
    float bearing = Float.NaN;
    float speed = Float.NaN;
    long timestamp;
  }

  /** Predicted arrival/departure at one stop of a trip. */
  static final class StopUpdate
  {
    int stopSequence = -1;
    String stopId = "";
    /** Seconds late (negative: early); Integer.MIN_VALUE if not given. */
    int arrivalDelay = Integer.MIN_VALUE;
    int departureDelay = Integer.MIN_VALUE;
    /** Epoch seconds, 0 if not given. */
    long arrivalTime;
    long departureTime;
    /** 1 skipped, 2 no data. */
    int scheduleRelationship;
  }

  private GtfsRealtime() {}

  /** Returns the stop updates of one trip from a TripUpdates feed, or null if the trip is not in it. */
  @Nullable
  static List<StopUpdate> parseTripUpdate(@NonNull byte[] data, @NonNull String tripId) throws IOException
  {
    final Reader feed = new Reader(data, 0, data.length);
    while (feed.hasMore())
    {
      final int tag = feed.readTag();
      if (tag >>> 3 != 2 || (tag & 7) != 2)
      {
        feed.skip(tag);
        continue;
      }
      final Reader entity = feed.readMessage();
      while (entity.hasMore())
      {
        final int et = entity.readTag();
        if (et >>> 3 != 3 || (et & 7) != 2) // FeedEntity.trip_update
        {
          entity.skip(et);
          continue;
        }
        final Reader tu = entity.readMessage();
        String id = null;
        final List<StopUpdate> updates = new ArrayList<>();
        while (tu.hasMore())
        {
          final int t = tu.readTag();
          if (t >>> 3 == 1 && (t & 7) == 2)
          {
            final Reader trip = tu.readMessage();
            while (trip.hasMore())
            {
              final int tt = trip.readTag();
              if (tt >>> 3 == 1 && (tt & 7) == 2)
                id = trip.readString();
              else
                trip.skip(tt);
            }
            if (!tripId.equals(id))
              break;
          }
          else if (t >>> 3 == 2 && (t & 7) == 2)
            updates.add(parseStopUpdate(tu.readMessage()));
          else
            tu.skip(t);
        }
        if (tripId.equals(id))
          return updates;
      }
    }
    return null;
  }

  @NonNull
  private static StopUpdate parseStopUpdate(@NonNull Reader r) throws IOException
  {
    final StopUpdate u = new StopUpdate();
    while (r.hasMore())
    {
      final int t = r.readTag();
      final int field = t >>> 3;
      if (field == 1 && (t & 7) == 0)
        u.stopSequence = (int) r.readVarint();
      else if ((field == 2 || field == 3) && (t & 7) == 2)
      {
        final Reader ev = r.readMessage();
        int delay = Integer.MIN_VALUE;
        long time = 0;
        while (ev.hasMore())
        {
          final int et = ev.readTag();
          if (et >>> 3 == 1 && (et & 7) == 0)
            delay = (int) ev.readVarint(); // int32: negatives arrive as 64-bit two's complement
          else if (et >>> 3 == 2 && (et & 7) == 0)
            time = ev.readVarint();
          else
            ev.skip(et);
        }
        if (field == 2)
        {
          u.arrivalDelay = delay;
          u.arrivalTime = time;
        }
        else
        {
          u.departureDelay = delay;
          u.departureTime = time;
        }
      }
      else if (field == 4 && (t & 7) == 2)
        u.stopId = r.readString();
      else if (field == 5 && (t & 7) == 0)
        u.scheduleRelationship = (int) r.readVarint();
      else
        r.skip(t);
    }
    return u;
  }

  @NonNull
  static List<Vehicle> parseVehicles(@NonNull byte[] data) throws IOException
  {
    final List<Vehicle> result = new ArrayList<>();
    final Reader feed = new Reader(data, 0, data.length);
    while (feed.hasMore())
    {
      final int tag = feed.readTag();
      if (tag >>> 3 == 2 && (tag & 7) == 2) // FeedMessage.entity
      {
        final Reader entity = feed.readMessage();
        while (entity.hasMore())
        {
          final int et = entity.readTag();
          if (et >>> 3 == 4 && (et & 7) == 2) // FeedEntity.vehicle
          {
            final Vehicle v = parseVehiclePosition(entity.readMessage());
            if (!Double.isNaN(v.lat) && !Double.isNaN(v.lon))
              result.add(v);
          }
          else
            entity.skip(et);
        }
      }
      else
        feed.skip(tag);
    }
    return result;
  }

  @NonNull
  private static Vehicle parseVehiclePosition(@NonNull Reader r) throws IOException
  {
    final Vehicle v = new Vehicle();
    while (r.hasMore())
    {
      final int tag = r.readTag();
      switch (tag >>> 3)
      {
      case 1 -> // trip
      {
        if ((tag & 7) != 2)
        {
          r.skip(tag);
          break;
        }
        final Reader trip = r.readMessage();
        while (trip.hasMore())
        {
          final int t = trip.readTag();
          if (t >>> 3 == 1 && (t & 7) == 2)
            v.tripId = trip.readString();
          else if (t >>> 3 == 5 && (t & 7) == 2)
            v.routeId = trip.readString();
          else if (t >>> 3 == 3 && (t & 7) == 2)
            v.startDate = trip.readString();
          else
            trip.skip(t);
        }
      }
      case 2 -> // position
      {
        if ((tag & 7) != 2)
        {
          r.skip(tag);
          break;
        }
        final Reader pos = r.readMessage();
        while (pos.hasMore())
        {
          final int t = pos.readTag();
          final int field = t >>> 3;
          if ((t & 7) == 5 && field == 1)
            v.lat = pos.readFloat();
          else if ((t & 7) == 5 && field == 2)
            v.lon = pos.readFloat();
          else if ((t & 7) == 5 && field == 3)
            v.bearing = pos.readFloat();
          else if ((t & 7) == 5 && field == 5)
            v.speed = pos.readFloat();
          else
            pos.skip(t);
        }
      }
      case 3 -> // current_stop_sequence
      {
        if ((tag & 7) == 0)
          v.currentStopSequence = (int) r.readVarint();
        else
          r.skip(tag);
      }
      case 4 -> // current_status
      {
        if ((tag & 7) == 0)
          v.currentStatus = (int) r.readVarint();
        else
          r.skip(tag);
      }
      case 5 -> // timestamp
      {
        if ((tag & 7) == 0)
          v.timestamp = r.readVarint();
        else
          r.skip(tag);
      }
      case 8 -> // vehicle descriptor
      {
        if ((tag & 7) != 2)
        {
          r.skip(tag);
          break;
        }
        final Reader desc = r.readMessage();
        while (desc.hasMore())
        {
          final int t = desc.readTag();
          if (t >>> 3 == 1 && (t & 7) == 2)
            v.id = desc.readString();
          else if (t >>> 3 == 2 && (t & 7) == 2)
            v.label = desc.readString();
          else
            desc.skip(t);
        }
      }
      default -> r.skip(tag);
      }
    }
    return v;
  }

  private static final class Reader
  {
    private final byte[] mData;
    private int mPos;
    private final int mEnd;

    Reader(byte[] data, int start, int end)
    {
      mData = data;
      mPos = start;
      mEnd = end;
    }

    boolean hasMore()
    {
      return mPos < mEnd;
    }

    int readTag() throws IOException
    {
      return (int) readVarint();
    }

    long readVarint() throws IOException
    {
      long result = 0;
      for (int shift = 0; shift < 64; shift += 7)
      {
        if (mPos >= mEnd)
          throw new IOException("Truncated varint");
        final byte b = mData[mPos++];
        result |= (long) (b & 0x7F) << shift;
        if ((b & 0x80) == 0)
          return result;
      }
      throw new IOException("Malformed varint");
    }

    float readFloat() throws IOException
    {
      if (mPos + 4 > mEnd)
        throw new IOException("Truncated float");
      final int bits = (mData[mPos] & 0xFF) | (mData[mPos + 1] & 0xFF) << 8 | (mData[mPos + 2] & 0xFF) << 16
                     | (mData[mPos + 3] & 0xFF) << 24;
      mPos += 4;
      return Float.intBitsToFloat(bits);
    }

    private int readLength() throws IOException
    {
      final long len = readVarint();
      if (len < 0 || mPos + len > mEnd)
        throw new IOException("Bad length");
      return (int) len;
    }

    Reader readMessage() throws IOException
    {
      final int len = readLength();
      final Reader r = new Reader(mData, mPos, mPos + len);
      mPos += len;
      return r;
    }

    String readString() throws IOException
    {
      final int len = readLength();
      final String s = new String(mData, mPos, len, java.nio.charset.StandardCharsets.UTF_8);
      mPos += len;
      return s;
    }

    void skip(int tag) throws IOException
    {
      switch (tag & 7)
      {
      case 0 -> readVarint();
      case 1 -> mPos += 8;
      case 2 ->
      {
        final int len = readLength(); // read before adding: mPos changes while reading the length
        mPos += len;
      }
      case 5 -> mPos += 4;
      default -> throw new IOException("Unsupported wire type " + (tag & 7));
      }
      if (mPos > mEnd)
        throw new IOException("Truncated field");
    }
  }
}
