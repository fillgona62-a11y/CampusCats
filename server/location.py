"""Campus footprint lookup for the web map and photo capture.

The footprint data is shared with the Go API. Coordinates are stored as
[longitude, latitude] pairs in WGS84 and converted to GCJ-02 when served to
AMap clients.
"""

import json
import math
from datetime import datetime, timedelta, timezone
from pathlib import Path

from media import Problem

FOOTPRINTS = Path(__file__).resolve().parent.parent / "backend" / "sylu_footprints.json"
SOURCES = ("amap", "device", "browser", "manual", "legacy")
CRS_VALUES = ("WGS84", "GCJ02")
SIDES = ("北侧", "东侧", "南侧", "西侧")


def _load():
    try:
        data = json.loads(FOOTPRINTS.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return {"boundary": [], "buildings": []}
    return {
        "boundary": data.get("boundary") or [],
        "buildings": data.get("buildings") or [],
    }


CAMPUS = _load()


def _valid_point(point):
    return (
        isinstance(point, (list, tuple)) and len(point) >= 2
        and type(point[0]) in (int, float) and type(point[1]) in (int, float)
        and -180 <= point[0] <= 180 and -90 <= point[1] <= 90
    )


def gcj_point(point):
    lng, lat = float(point[0]), float(point[1])
    if lng < 72.004 or lng > 137.8347 or lat < .8293 or lat > 55.8271:
        return (lng, lat)
    x, y = lng - 105, lat - 35
    sin, pi = math.sin, math.pi
    common = (20 * sin(6 * x * pi) + 20 * sin(2 * x * pi)) * 2 / 3
    d_lat = -100 + 2 * x + 3 * y + .2 * y * y + .1 * x * y + .2 * math.sqrt(abs(x)) + common
    d_lat += (20 * sin(y * pi) + 40 * sin(y / 3 * pi)) * 2 / 3
    d_lat += (160 * sin(y / 12 * pi) + 320 * sin(y * pi / 30)) * 2 / 3
    d_lng = 300 + x + 2 * y + .1 * x * x + .1 * x * y + .1 * math.sqrt(abs(x)) + common
    d_lng += (20 * sin(x * pi) + 40 * sin(x / 3 * pi)) * 2 / 3
    d_lng += (150 * sin(x / 12 * pi) + 300 * sin(x / 30 * pi)) * 2 / 3
    radius, eccentricity = 6378245.0, .00669342162296594323
    rad = lat * pi / 180
    magic = 1 - eccentricity * sin(rad) * sin(rad)
    root = math.sqrt(magic)
    d_lat = d_lat * 180 / (radius * (1 - eccentricity) / (magic * root) * pi)
    d_lng = d_lng * 180 / (radius / root * math.cos(rad) * pi)
    return (lng + d_lng, lat + d_lat)


def _wgs_point(loc):
    target = (loc["longitude"], loc["latitude"])
    if loc["crs"] != "GCJ02":
        return target
    point = target
    for _ in range(4):
        shifted = gcj_point(point)
        point = (point[0] + target[0] - shifted[0], point[1] + target[1] - shifted[1])
    return point


def _timestamp(value):
    if not isinstance(value, str) or not value:
        return None
    try:
        stamp = datetime.fromisoformat(value.replace("Z", "+00:00"))
    except ValueError:
        return None
    if stamp.tzinfo is None:
        return None
    return stamp


def decode_location(value):
    if not isinstance(value, dict):
        return None
    lat, lng = value.get("latitude"), value.get("longitude")
    crs, source = value.get("crs"), value.get("source")
    accuracy, measured = value.get("accuracy_m"), value.get("measured_at")
    if (
        type(lat) not in (int, float) or type(lng) not in (int, float)
        or not (-90 <= lat <= 90 and -180 <= lng <= 180)
        or crs not in CRS_VALUES or source not in SOURCES
    ):
        return None
    if accuracy is not None and (
        type(accuracy) not in (int, float) or not (0 < accuracy <= 10000)
    ):
        return None
    if source in ("amap", "device", "browser"):
        stamp = _timestamp(measured)
        if stamp is None or stamp.astimezone(timezone.utc) > datetime.now(timezone.utc) + timedelta(minutes=5) or accuracy is None:
            return None
    elif measured:
        return None
    return {
        "longitude": float(lng), "latitude": float(lat), "crs": crs, "source": source,
        "accuracy_m": float(accuracy) if accuracy is not None else None,
        "measured_at": measured,
    }


def inside_ring(point, ring):
    inside = False
    for i in range(1, len(ring)):
        a, b = ring[i - 1], ring[i]
        if (a[1] > point[1]) != (b[1] > point[1]) and (
            point[0] < (b[0] - a[0]) * (point[1] - a[1]) / (b[1] - a[1]) + a[0]
        ):
            inside = not inside
    return inside


def footprint_distance(point, rings):
    best, closest = math.inf, (0.0, 0.0)
    projection = math.cos(point[1] * math.pi / 180) * 111195
    inside = False

    def to_metres(q):
        return ((q[0] - point[0]) * projection, (q[1] - point[1]) * 111195)

    for ring in rings:
        if inside_ring(point, ring):
            inside = not inside
        for i in range(1, len(ring)):
            a, z = to_metres(ring[i - 1]), to_metres(ring[i])
            dx, dy = z[0] - a[0], z[1] - a[1]
            size = dx * dx + dy * dy
            if size == 0:
                continue
            t = max(0, min(1, (-a[0] * dx - a[1] * dy) / size))
            q = (a[0] + t * dx, a[1] + t * dy)
            distance = math.hypot(q[0], q[1])
            if distance < best:
                best, closest = distance, q
    if inside:
        return 0.0, closest
    return best, closest


def clearly_outside(point, building, side, radius):
    lat_scale = 111195.0
    lng_scale = lat_scale * math.cos(point[1] * math.pi / 180)
    for ring in building.get("rings") or []:
        for vertex in ring:
            x, y = (point[0] - vertex[0]) * lng_scale, (point[1] - vertex[1]) * lat_scale
            if (y, x, -y, -x)[side] <= radius:
                return False
    return True


def describe_location(loc, campus=None):
    campus = campus or CAMPUS
    boundary = campus.get("boundary") or []
    if not inside_ring(_wgs_point(loc), boundary):
        return {"confidence": "outside"}
    point = _wgs_point(loc)
    fallback = {"area": "沈阳理工大学校内", "confidence": "campus"}
    nearby = []
    for building in campus.get("buildings") or []:
        distance, nearest = footprint_distance(point, building.get("rings") or [])
        if distance <= 65:
            nearby.append((building, distance, nearest))
    nearby.sort(key=lambda item: item[1])
    if not nearby:
        return fallback
    radius = 5.0
    if loc.get("accuracy_m") is not None:
        radius += loc["accuracy_m"]
    _, perimeter = footprint_distance(point, [boundary])
    if math.hypot(perimeter[0], perimeter[1]) <= radius:
        fallback["confidence"] = "ambiguous"
        return fallback
    closest, closest_distance = nearby[0][0], nearby[0][1]
    candidates = []
    for building, distance, _ in nearby:
        name = building.get("name") or ""
        if name and distance <= closest_distance + max(20, 2 * radius):
            candidates.append(name)
            if len(candidates) == 3:
                break
    if candidates:
        fallback["candidates"] = candidates
    if loc["source"] != "manual" and (loc.get("accuracy_m") is None or loc["accuracy_m"] > 20):
        fallback["confidence"] = "approximate"
        return fallback
    if (
        not closest.get("name") or closest_distance > 45
        or (len(nearby) > 1 and nearby[1][1] - closest_distance <= 2 * radius)
    ):
        fallback["confidence"] = "ambiguous"
        return fallback
    fallback["area"] = closest["name"] + "附近"
    fallback["confidence"] = "building"
    if closest.get("estimated"):
        fallback["confidence"] = "confirm"
        return fallback
    if closest_distance <= radius:
        return fallback
    nearest = nearby[0][2]
    bearing = math.atan2(-nearest[0], -nearest[1]) * 180 / math.pi + 360
    bearing %= 360
    side = int(math.floor(bearing / 90 + .5)) % 4
    delta = abs((bearing - side * 90 + 540) % 360 - 180)
    margin = math.asin(min(1.0, radius / closest_distance)) * 180 / math.pi
    if delta + margin < 45 and clearly_outside(point, closest, side, radius):
        fallback["area"] = closest["name"] + SIDES[side]
        fallback["confidence"] = "side"
    return fallback


def places(campus=None):
    campus = campus or CAMPUS
    values = []
    for building in campus.get("buildings") or []:
        if not building.get("name"):
            continue
        point = gcj_point(building.get("center") or (0, 0))
        values.append({
            "name": building["name"], "longitude": point[0], "latitude": point[1],
            "estimated": bool(building.get("estimated")),
        })
    return {"places": values}


def resolve(value):
    loc = decode_location(value)
    if loc is None:
        raise Problem("定位坐标、来源或测量时间无效。")
    return describe_location(loc)
