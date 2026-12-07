package main

import (
	"fmt"
	"math"
	"net/http/httptest"
	"strings"
	"testing"
)

func rectangle(x, y, w, h float64) []coordinate {
	return []coordinate{{x, y}, {x + w, y}, {x + w, y + h}, {x, y + h}, {x, y}}
}

func TestDescribeLocation(t *testing.T) {
	campus := campusFootprints{
		Boundary: rectangle(123.48, 41.70, .03, .03),
		Buildings: []campusBuilding{
			{Name: "信息楼", Rings: [][]coordinate{rectangle(123.49, 41.72, .0006, .0008)}},
			{Name: "综合楼B区", Estimated: true, Rings: [][]coordinate{rectangle(123.4914, 41.72, .0006, .0008)}},
		},
	}
	accurate, weak := 5.0, 50.0
	for _, tc := range []struct {
		name     string
		point    coordinate
		accuracy *float64
		area     string
		level    string
	}{
		{"east exterior", coordinate{123.4908, 41.7204}, &accurate, "信息楼东侧", "side"},
		{"below error radius", coordinate{123.49063, 41.7204}, &accurate, "信息楼附近", "building"},
		{"between buildings", coordinate{123.491, 41.7204}, &accurate, "沈阳理工大学校内", "ambiguous"},
		{"weak signal", coordinate{123.4908, 41.7204}, &weak, "沈阳理工大学校内", "approximate"},
		{"uncertain teaching section", coordinate{123.4922, 41.7204}, &accurate, "综合楼B区附近", "confirm"},
		{"outside campus", coordinate{123.45, 41.7204}, &accurate, "", "outside"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			fix := sightingLocation{Latitude: tc.point[1], Longitude: tc.point[0], CRS: "WGS84", Source: "device", Accuracy: tc.accuracy}
			got := describeLocation(fix, campus)
			if got.Area != tc.area || got.Confidence != tc.level {
				t.Fatalf("got %+v; want %s (%s)", got, tc.area, tc.level)
			}
			p := gcjPoint(tc.point)
			fix.Latitude, fix.Longitude, fix.CRS = p[1], p[0], "GCJ02"
			position := fix.wgsPoint()
			if math.Hypot(position[0]-tc.point[0], position[1]-tc.point[1]) > .0000001 {
				t.Fatalf("GCJ-02 conversion moved the original point: %v vs %v", position, tc.point)
			}
			if got := describeLocation(fix, campus); got.Area != tc.area || got.Confidence != tc.level {
				t.Fatalf("GCJ-02 fix produced another description: %+v", got)
			}
		})
	}
}

func TestCampusBuildingCoverage(t *testing.T) {
	names := map[string]bool{}
	for _, b := range campusPlaces.Buildings {
		if b.Name != "" && len(b.Rings) > 0 {
			names[b.Name] = true
		}
	}
	needed := []string{"综合楼A区", "综合楼B区", "综合楼C区", "信息楼"}
	for i := 1; i <= 16; i++ {
		needed = append(needed, fmt.Sprintf("学生公寓%d号楼", i))
	}
	for _, name := range needed {
		if !names[name] {
			t.Errorf("missing footprint for %s", name)
		}
	}
}

func TestLocationPayload(t *testing.T) {
	for _, body := range []string{
		`{"longitude":123.49,"crs":"GCJ02","source":"manual"}`,
		`{"longitude":123.49,"latitude":41.72,"crs":"UNKNOWN","source":"manual"}`,
		`{"longitude":123.49,"latitude":41.72,"crs":"GCJ02","source":"amap","accuracy_m":7}`,
	} {
		if _, ok := decodeLocation([]byte(body)); ok {
			t.Errorf("accepted invalid location: %s", body)
		}
	}
	row := map[string]any{"latitude": 41.72, "longitude": 123.49, "location_accuracy": 20.0}
	putSightingLocation(row)
	if loc, ok := row["location"].(sightingLocation); !ok || loc.CRS != "WGS84" || loc.Source != "legacy" {
		t.Fatalf("legacy record did not retain its WGS84 interpretation: %+v", row)
	}
	req := httptest.NewRequest("POST", "/api/map/resolve-location",
		strings.NewReader(`{"longitude":123.47,"latitude":41.72,"crs":"WGS84","source":"manual"}`))
	req.Header.Set("Content-Type", "application/json")
	resp := httptest.NewRecorder()
	if err := (&server{}).resolveLocation(resp, req); err != nil || resp.Code != 200 {
		t.Fatalf("manual point failed: %d %v", resp.Code, err)
	}
}
