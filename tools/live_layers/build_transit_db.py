#!/usr/bin/env python3
"""Builds the compact timetable database used by the app's live trains and trams layer.

Reads Transport Victoria's GTFS Schedule zip (metro trains = folder 2, trams = folder 3) and writes a SQLite file with
stop patterns and timings de-duplicated, so a trip costs a few bytes. Blobs are unsigned LEB128 varint lists.

Also reads any flat GTFS zip filtered to some route types, e.g. Translink SEQ rail and tram.

Usage: build_transit_db.py gtfs.zip out.sqlite [route_types]
"""

import csv
import io
import os
import sqlite3
import sys
import zipfile

MODES = ("2", "3")
SHAPE_TOLERANCE_DEG = 0.00004  # ~4 m


def varints(values):
    out = bytearray()
    for v in values:
        if v < 0:
            raise ValueError(f"negative value {v}")
        while True:
            b = v & 0x7F
            v >>= 7
            if v:
                out.append(b | 0x80)
            else:
                out.append(b)
                break
    return bytes(out)


def zigzag(v):
    return (v << 1) ^ (v >> 63)


def parse_time(s):
    h, m, sec = s.split(":")
    return int(h) * 3600 + int(m) * 60 + int(sec)


def rows(zf, name):
    with zf.open(name) as f:
        yield from csv.DictReader(io.TextIOWrapper(f, encoding="utf-8-sig"))


def simplify(points, tol):
    """Douglas-Peucker on (lat, lon) pairs, iterative."""
    if len(points) < 3:
        return points
    keep = [False] * len(points)
    keep[0] = keep[-1] = True
    stack = [(0, len(points) - 1)]
    tol2 = tol * tol
    while stack:
        a, b = stack.pop()
        ax, ay = points[a]
        bx, by = points[b]
        dx, dy = bx - ax, by - ay
        seg2 = dx * dx + dy * dy
        best, best_i = -1.0, -1
        for i in range(a + 1, b):
            px, py = points[i]
            if seg2 == 0:
                d2 = (px - ax) ** 2 + (py - ay) ** 2
            else:
                t = max(0.0, min(1.0, ((px - ax) * dx + (py - ay) * dy) / seg2))
                d2 = (px - ax - t * dx) ** 2 + (py - ay - t * dy) ** 2
            if d2 > best:
                best, best_i = d2, i
        if best > tol2:
            keep[best_i] = True
            stack.append((a, best_i))
            stack.append((best_i, b))
    return [p for p, k in zip(points, keep) if k]


def encode_shape(points):
    out, plat, plon = [], 0, 0
    for lat, lon in points:
        ilat, ilon = round(lat * 1e5), round(lon * 1e5)
        out.append(zigzag(ilat - plat))
        out.append(zigzag(ilon - plon))
        plat, plon = ilat, ilon
    return varints(out)


def add_feed(db, zf, route_types, state):
    """Adds one GTFS feed. With route_types, keeps only those routes and the trips, stops and shapes they use."""
    stop_index, patterns, timings, shape_index = state["stops"], state["patterns"], state["timings"], state["shapes"]
    routes = set()
    for r in rows(zf, "routes.txt"):
        if route_types is not None and r.get("route_type", "") not in route_types:
            continue
        routes.add(r["route_id"])
        db.execute("INSERT OR REPLACE INTO routes VALUES (?,?,?,?)",
                   (r["route_id"], r["route_short_name"], r["route_long_name"], r.get("route_color", "")))
    trips = {}
    for r in rows(zf, "trips.txt"):
        if r["route_id"] in routes:
            trips[r["trip_id"]] = (r["route_id"], r.get("trip_headsign", ""), r.get("shape_id", ""))
    # Timing points that aren't passenger stops (e.g. Translink's "Southport turnback", "GCN relief point").
    timing_points = set()
    if route_types is not None:
        for r in rows(zf, "stops.txt"):
            name = r["stop_name"].lower()
            if not r.get("platform_code") and ("turnback" in name or "relief point" in name):
                timing_points.add(r["stop_id"])
    # stop_times is usually sorted by trip, but don't rely on it.
    per_trip = {}
    for r in rows(zf, "stop_times.txt"):
        if r["trip_id"] not in trips or r["stop_id"] in timing_points:
            continue
        if r.get("pickup_type") == "1" and r.get("drop_off_type") == "1":
            continue
        per_trip.setdefault(r["trip_id"], []).append(
            (int(r["stop_sequence"]), r["stop_id"],
             parse_time(r["arrival_time"] or r["departure_time"]),
             parse_time(r["departure_time"] or r["arrival_time"])))
    used_stops = {st[1] for sts in per_trip.values() for st in sts} if route_types is not None else None
    for r in rows(zf, "stops.txt"):
        if r["stop_id"] in stop_index or r.get("location_type", "") not in ("", "0"):
            continue
        if used_stops is not None and r["stop_id"] not in used_stops:
            continue
        idx = len(stop_index)
        stop_index[r["stop_id"]] = idx
        db.execute("INSERT INTO stops VALUES (?,?,?,?,?,?)",
                   (idx, r["stop_id"], r["stop_name"], r.get("platform_code", ""),
                    float(r["stop_lat"]), float(r["stop_lon"])))
    used_shapes = {t[2] for t in trips.values()}
    if "shapes.txt" in zf.namelist():
        shape_points = {}
        for r in rows(zf, "shapes.txt"):
            if r["shape_id"] in used_shapes:
                shape_points.setdefault(r["shape_id"], []).append(
                    (int(r["shape_pt_sequence"]), float(r["shape_pt_lat"]), float(r["shape_pt_lon"])))
        for sid, pts in shape_points.items():
            pts.sort()
            simple = simplify([(p[1], p[2]) for p in pts], SHAPE_TOLERANCE_DEG)
            idx = len(shape_index)
            shape_index[sid] = idx
            db.execute("INSERT INTO shapes VALUES (?,?)", (idx, encode_shape(simple)))
    count = 0
    for trip_id, sts in per_trip.items():
        sts.sort()
        ids = [stop_index.get(s[1], -1) for s in sts]
        if any(i < 0 for i in ids):
            continue
        stops_key = tuple(ids)
        seqs = tuple(s[0] for s in sts)
        seq_blob = b"" if seqs == tuple(range(1, len(seqs) + 1)) else varints(seqs)
        pkey = (stops_key, seq_blob)
        if pkey not in patterns:
            patterns[pkey] = len(patterns)
            db.execute("INSERT INTO patterns VALUES (?,?,?)", (patterns[pkey], varints(stops_key), seq_blob))
        start = sts[0][2]
        # Per stop: arrival offset from the previous departure, then dwell time.
        flat, prev = [], start
        for _, _, arr, dep in sts:
            flat.append(max(0, arr - prev))
            flat.append(max(0, dep - arr))
            prev = max(prev, dep)
        tkey = tuple(flat)
        if tkey not in timings:
            timings[tkey] = len(timings)
            db.execute("INSERT INTO timings VALUES (?,?)", (timings[tkey], varints(tkey)))
        route_id, headsign, shape_id = trips[trip_id]
        db.execute("INSERT INTO trips VALUES (?,?,?,?,?,?,?)",
                   (trip_id, route_id, headsign, patterns[pkey], timings[tkey], start, shape_index.get(shape_id, -1)))
        count += 1
    return count


def main(gtfs_path, out_path, route_types=None):
    if os.path.exists(out_path):
        os.remove(out_path)
    db = sqlite3.connect(out_path)
    db.executescript(
        """
        PRAGMA page_size = 4096;
        CREATE TABLE meta(key TEXT PRIMARY KEY, value TEXT);
        CREATE TABLE routes(route_id TEXT PRIMARY KEY, short_name TEXT, long_name TEXT, color TEXT) WITHOUT ROWID;
        CREATE TABLE stops(id INTEGER PRIMARY KEY, stop_id TEXT, name TEXT, platform TEXT, lat REAL, lon REAL);
        CREATE TABLE patterns(id INTEGER PRIMARY KEY, stops BLOB, seqs BLOB);
        CREATE TABLE timings(id INTEGER PRIMARY KEY, times BLOB);
        CREATE TABLE shapes(id INTEGER PRIMARY KEY, points BLOB);
        CREATE TABLE trips(trip_id TEXT PRIMARY KEY, route_id TEXT, headsign TEXT, pattern INTEGER,
                           timing INTEGER, start INTEGER, shape INTEGER) WITHOUT ROWID;
        """
    )
    state = {"stops": {}, "patterns": {}, "timings": {}, "shapes": {}}
    stats = {}
    with zipfile.ZipFile(gtfs_path) as outer:
        if route_types is None:
            # Transport Victoria: one inner feed per mode.
            for mode in MODES:
                inner = zipfile.ZipFile(io.BytesIO(outer.read(f"{mode}/google_transit.zip")))
                stats[mode] = add_feed(db, inner, None, state)
        else:
            stats["+".join(sorted(route_types))] = add_feed(db, outer, route_types, state)
    stop_index, patterns, timings, shape_index = state["stops"], state["patterns"], state["timings"], state["shapes"]
    db.execute("INSERT INTO meta VALUES ('version', '1')")
    db.execute("INSERT INTO meta VALUES ('source', ?)", (os.path.basename(gtfs_path),))
    db.commit()
    db.execute("VACUUM")
    db.close()
    print(f"trips {stats}, stops {len(stop_index)}, patterns {len(patterns)}, timings {len(timings)}, "
          f"shapes {len(shape_index)}, size {os.path.getsize(out_path) / 1e6:.1f} MB")


if __name__ == "__main__":
    # Optional third argument: comma-separated GTFS route_types to keep from a single flat feed (e.g. "0,2").
    main(sys.argv[1], sys.argv[2], set(sys.argv[3].split(",")) if len(sys.argv) > 3 else None)
