package main

import (
	_ "embed"
	"encoding/json"
	"math"
	"net/http"
	"sort"
	"time"
)

type coordinate [2]float64 // longitude, latitude

type sightingLocation struct {
	Longitude float64  `json:"longitude"`
	Latitude  float64  `json:"latitude"`
	CRS       string   `json:"crs"`
	Source    string   `json:"source"`
	Accuracy  *float64 `json:"accuracy_m,omitempty"`
	Measured  string   `json:"measured_at,omitempty"`
}

type campusBuilding struct {
	Name      string         `json:"name"`
	Center    coordinate     `json:"center"`
	Rings     [][]coordinate `json:"rings"`
	Estimated bool           `json:"estimated"`
}

type campusFootprints struct {
	Boundary  []coordinate     `json:"boundary"`
	Buildings []campusBuilding `json:"buildings"`
}

//go:embed sylu_footprints.json
var footprintData []byte

var campusPlaces = func() campusFootprints {
	var places campusFootprints
	if err := json.Unmarshal(footprintData, &places); err != nil {
		panic(err)
	}
	return places
}()

func validCoordinates(p coordinate) bool {
	return p[0] >= -180 && p[0] <= 180 && p[1] >= -90 && p[1] <= 90
}

func decodeLocation(raw []byte) (*sightingLocation, bool) {
	loc := &sightingLocation{Longitude: math.NaN(), Latitude: math.NaN()}
	if len(raw) == 0 || json.Unmarshal(raw, loc) != nil ||
		!validCoordinates(coordinate{loc.Longitude, loc.Latitude}) ||
		(loc.CRS != "WGS84" && loc.CRS != "GCJ02") {
		return nil, false
	}
	switch loc.Source {
	case "amap", "device", "browser":
		measured, err := time.Parse(time.RFC3339Nano, loc.Measured)
		if err != nil || measured.After(time.Now().Add(5*time.Minute)) || loc.Accuracy == nil {
			return nil, false
		}
	case "manual", "legacy":
		if loc.Measured != "" {
			return nil, false
		}
	default:
		return nil, false
	}
	if loc.Accuracy != nil && !(*loc.Accuracy > 0 && *loc.Accuracy <= 10000) {
		return nil, false
	}
	return loc, true
}

func putSightingLocation(row map[string]any) {
	stored, _ := row["location_json"].(string)
	delete(row, "location_json")
	if loc, ok := decodeLocation([]byte(stored)); ok {
		row["location"] = loc
		return
	}
	lat, hasLat := row["latitude"].(float64)
	lng, hasLng := row["longitude"].(float64)
	if hasLat && hasLng && validCoordinates(coordinate{lng, lat}) {
		location := sightingLocation{Latitude: lat, Longitude: lng, CRS: "WGS84", Source: "legacy"}
		if accuracy, ok := row["location_accuracy"].(float64); ok && accuracy > 0 && accuracy <= 10000 {
			location.Accuracy = &accuracy
		}
		row["location"] = location
	}
}

func gcjPoint(p coordinate) coordinate {
	lng, lat := p[0], p[1]
	if lng < 72.004 || lng > 137.8347 || lat < .8293 || lat > 55.8271 {
		return p
	}
	x, y := lng-105, lat-35
	sin := math.Sin
	pi := math.Pi
	common := (20*sin(6*x*pi) + 20*sin(2*x*pi)) * 2 / 3
	dLat := -100 + 2*x + 3*y + .2*y*y + .1*x*y + .2*math.Sqrt(math.Abs(x)) + common
	dLat += (20*sin(y*pi)+40*sin(y/3*pi))*2/3 + (160*sin(y/12*pi)+320*sin(y*pi/30))*2/3
	dLng := 300 + x + 2*y + .1*x*x + .1*x*y + .1*math.Sqrt(math.Abs(x)) + common
	dLng += (20*sin(x*pi)+40*sin(x/3*pi))*2/3 + (150*sin(x/12*pi)+300*sin(x/30*pi))*2/3
	const radius, eccentricity = 6378245.0, .00669342162296594323
	rad := lat * pi / 180
	magic := 1 - eccentricity*sin(rad)*sin(rad)
	root := math.Sqrt(magic)
	dLat = dLat * 180 / (radius * (1 - eccentricity) / (magic * root) * pi)
	dLng = dLng * 180 / (radius / root * math.Cos(rad) * pi)
	return coordinate{lng + dLng, lat + dLat}
}

func (loc sightingLocation) wgsPoint() coordinate {
	target := coordinate{loc.Longitude, loc.Latitude}
	wgs := target
	if loc.CRS == "GCJ02" {
		for range 4 {
			shifted := gcjPoint(wgs)
			wgs[0] += target[0] - shifted[0]
			wgs[1] += target[1] - shifted[1]
		}
	}
	return wgs
}

func (s *server) mapPlaces(w http.ResponseWriter, _ *http.Request) error {
	places := make([]map[string]any, 0)
	for _, b := range campusPlaces.Buildings {
		if b.Name != "" {
			point := gcjPoint(b.Center)
			places = append(places, map[string]any{
				"name": b.Name, "longitude": point[0], "latitude": point[1], "estimated": b.Estimated,
			})
		}
	}
	writeJSON(w, http.StatusOK, map[string]any{"places": places})
	return nil
}

func (s *server) resolveLocation(w http.ResponseWriter, r *http.Request) error {
	var raw json.RawMessage
	if err := readJSON(w, r, 2048, &raw); err != nil {
		return err
	}
	loc, ok := decodeLocation(raw)
	if !ok {
		return problem(http.StatusBadRequest, "定位坐标、来源或测量时间无效。")
	}
	writeJSON(w, http.StatusOK, describeLocation(*loc, campusPlaces))
	return nil
}

type placeDescription struct {
	Area       string   `json:"area,omitempty"`
	Confidence string   `json:"confidence"`
	Candidates []string `json:"candidates,omitempty"`
}

type nearbyBuilding struct {
	building campusBuilding
	distance float64
	nearest  coordinate // closest perimeter point relative to the sighting, in metres
}

func describeLocation(loc sightingLocation, campus campusFootprints) placeDescription {
	point := loc.wgsPoint()
	if !insideRing(point, campus.Boundary) {
		return placeDescription{Confidence: "outside"}
	}
	fallback := placeDescription{Area: "沈阳理工大学校内", Confidence: "campus"}
	nearby := make([]nearbyBuilding, 0, len(campus.Buildings))
	for _, b := range campus.Buildings {
		distance, nearest := footprintDistance(point, b)
		if distance <= 65 {
			nearby = append(nearby, nearbyBuilding{b, distance, nearest})
		}
	}
	sort.SliceStable(nearby, func(i, j int) bool { return nearby[i].distance < nearby[j].distance })
	if len(nearby) == 0 {
		return fallback
	}
	radius := 5.0 // Building footprints are derived from rooftop data.
	if loc.Accuracy != nil {
		radius += *loc.Accuracy
	}
	if _, perimeter := footprintDistance(point, campusBuilding{Rings: [][]coordinate{campus.Boundary}}); math.Hypot(perimeter[0], perimeter[1]) <= radius {
		fallback.Confidence = "ambiguous"
		return fallback
	}
	closest := nearby[0]
	for _, candidate := range nearby {
		name := candidate.building.Name
		if name != "" && candidate.distance <= closest.distance+math.Max(20, 2*radius) {
			fallback.Candidates = append(fallback.Candidates, name)
			if len(fallback.Candidates) == 3 {
				break
			}
		}
	}
	if loc.Source != "manual" && (loc.Accuracy == nil || *loc.Accuracy > 20) {
		fallback.Confidence = "approximate"
		return fallback
	}
	if closest.building.Name == "" || closest.distance > 45 ||
		(len(nearby) > 1 && nearby[1].distance-closest.distance <= 2*radius) {
		fallback.Confidence = "ambiguous"
		return fallback
	}
	fallback.Area = closest.building.Name + "附近"
	fallback.Confidence = "building"
	if closest.building.Estimated {
		fallback.Confidence = "confirm"
		return fallback
	}
	if closest.distance <= radius {
		return fallback
	}
	// An angular margin keeps the whole error circle on the same side of the
	// closest perimeter point. Diagonal or nearly tied sides keep the building name.
	bearing := math.Mod(math.Atan2(-closest.nearest[0], -closest.nearest[1])*180/math.Pi+360, 360)
	side := int(math.Round(bearing/90)) % 4
	delta := math.Abs(math.Mod(bearing-float64(side*90)+540, 360) - 180)
	margin := math.Asin(radius/closest.distance) * 180 / math.Pi
	if delta+margin < 45 && clearlyOutside(point, closest.building, side, radius) {
		fallback.Area = closest.building.Name + [...]string{"北侧", "东侧", "南侧", "西侧"}[side]
		fallback.Confidence = "side"
	}
	return fallback
}

func clearlyOutside(point coordinate, building campusBuilding, side int, radius float64) bool {
	const latScale = 111195.0
	lngScale := latScale * math.Cos(point[1]*math.Pi/180)
	for _, ring := range building.Rings {
		for _, vertex := range ring {
			x, y := (point[0]-vertex[0])*lngScale, (point[1]-vertex[1])*latScale
			if [...]float64{y, x, -y, -x}[side] <= radius {
				return false
			}
		}
	}
	return true
}

func footprintDistance(p coordinate, b campusBuilding) (float64, coordinate) {
	best, closest := math.Inf(1), coordinate{}
	projection := math.Cos(p[1]*math.Pi/180) * 111195
	toMetres := func(q coordinate) coordinate {
		return coordinate{(q[0] - p[0]) * projection, (q[1] - p[1]) * 111195}
	}
	inside := false
	for _, ring := range b.Rings {
		if insideRing(p, ring) {
			inside = !inside
		}
		for i := 1; i < len(ring); i++ {
			a, z := toMetres(ring[i-1]), toMetres(ring[i])
			dx, dy := z[0]-a[0], z[1]-a[1]
			size := dx*dx + dy*dy
			if size == 0 {
				continue
			}
			t := math.Max(0, math.Min(1, (-a[0]*dx-a[1]*dy)/size))
			q := coordinate{a[0] + t*dx, a[1] + t*dy}
			if d := math.Hypot(q[0], q[1]); d < best {
				best, closest = d, q
			}
		}
	}
	if inside {
		return 0, closest
	}
	return best, closest
}

func insideRing(p coordinate, ring []coordinate) bool {
	inside := false
	for i := 1; i < len(ring); i++ {
		a, b := ring[i-1], ring[i]
		if (a[1] > p[1]) != (b[1] > p[1]) &&
			p[0] < (b[0]-a[0])*(p[1]-a[1])/(b[1]-a[1])+a[0] {
			inside = !inside
		}
	}
	return inside
}
