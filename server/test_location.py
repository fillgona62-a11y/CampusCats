"""Tests for campus footprint descriptions shared with the Go API."""

import math
import unittest
from datetime import datetime, timedelta, timezone

import location


def rectangle(x, y, w, h):
    return [[x, y], [x + w, y], [x + w, y + h], [x, y + h], [x, y]]


class LocationTest(unittest.TestCase):
    def test_describe_location(self):
        campus = {
            "boundary": rectangle(123.48, 41.70, .03, .03),
            "buildings": [
                {"name": "信息楼", "rings": [rectangle(123.49, 41.72, .0006, .0008)]},
                {"name": "综合楼B区", "estimated": True,
                 "rings": [rectangle(123.4914, 41.72, .0006, .0008)]},
            ],
        }
        accurate, weak = 5.0, 50.0
        cases = [
            ("east exterior", (123.4908, 41.7204), accurate, "信息楼东侧", "side"),
            ("below error radius", (123.49063, 41.7204), accurate, "信息楼附近", "building"),
            ("between buildings", (123.491, 41.7204), accurate, "沈阳理工大学校内", "ambiguous"),
            ("weak signal", (123.4908, 41.7204), weak, "沈阳理工大学校内", "approximate"),
            ("uncertain teaching section", (123.4922, 41.7204), accurate, "综合楼B区附近", "confirm"),
            ("outside campus", (123.45, 41.7204), accurate, "", "outside"),
        ]
        for name, point, accuracy, area, confidence in cases:
            with self.subTest(name=name):
                fix = {
                    "longitude": point[0], "latitude": point[1], "crs": "WGS84",
                    "source": "device", "accuracy_m": accuracy,
                    "measured_at": datetime.now(timezone.utc).isoformat(),
                }
                got = location.describe_location(fix, campus)
                self.assertEqual((got.get("area", ""), got["confidence"]), (area, confidence))
                shifted = location.gcj_point(point)
                fix["longitude"], fix["latitude"], fix["crs"] = shifted[0], shifted[1], "GCJ02"
                wgs = location._wgs_point(fix)
                self.assertLess(math.hypot(wgs[0] - point[0], wgs[1] - point[1]), .0000001)
                got = location.describe_location(fix, campus)
                self.assertEqual((got.get("area", ""), got["confidence"]), (area, confidence))

    def test_campus_building_coverage(self):
        names = {
            building["name"]
            for building in location.CAMPUS["buildings"]
            if building.get("name") and building.get("rings")
        }
        needed = ["综合楼A区", "综合楼B区", "综合楼C区", "信息楼"]
        needed += [f"学生公寓{i}号楼" for i in range(1, 17)]
        for name in needed:
            self.assertIn(name, names)

    def test_decode_location(self):
        for body in (
            {"longitude": 123.49, "crs": "GCJ02", "source": "manual"},
            {"longitude": 123.49, "latitude": 41.72, "crs": "UNKNOWN", "source": "manual"},
            {"longitude": 123.49, "latitude": 41.72, "crs": "GCJ02", "source": "amap", "accuracy_m": 7},
        ):
            self.assertIsNone(location.decode_location(body))
        recent = datetime.now(timezone.utc).isoformat()
        self.assertIsNotNone(location.decode_location({
            "longitude": 123.49, "latitude": 41.72, "crs": "WGS84", "source": "device",
            "accuracy_m": 8, "measured_at": recent,
        }))
        stale = (datetime.now(timezone.utc) - timedelta(hours=1)).isoformat()
        self.assertIsNone(location.decode_location({
            "longitude": 123.49, "latitude": 41.72, "crs": "WGS84", "source": "manual",
            "measured_at": stale,
        }))

    def test_places_use_gcj_coordinates(self):
        result = location.places()
        self.assertTrue(result["places"])
        by_name = {place["name"]: place for place in result["places"]}
        self.assertIn("信息楼", by_name)
        for place in result["places"]:
            self.assertLessEqual(abs(place["longitude"] - 123.49), .05)
            self.assertLessEqual(abs(place["latitude"] - 41.72), .05)


if __name__ == "__main__":
    unittest.main()
