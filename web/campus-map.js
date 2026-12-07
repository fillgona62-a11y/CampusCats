import { api, back, busy, esc, head } from './ui.js';

const campusCenter = [123.493886, 41.727829];
export function wgs84ToGcj02(lat, lng) {
    const PI = Math.PI, a = 6378245.0, ee = 0.00669342162296594323;
    if (lng < 72.004 || lng > 137.8347 || lat < 0.8293 || lat > 55.8271) return [lng, lat];
    const transformLat = (x, y) => {
        let r = -100 + 2 * x + 3 * y + 0.2 * y * y + 0.1 * x * y + 0.2 * Math.sqrt(Math.abs(x));
        r += (20 * Math.sin(6 * x * PI) + 20 * Math.sin(2 * x * PI)) * 2 / 3;
        r += (20 * Math.sin(y * PI) + 40 * Math.sin(y / 3 * PI)) * 2 / 3;
        r += (160 * Math.sin(y / 12 * PI) + 320 * Math.sin(y * PI / 30)) * 2 / 3;
        return r;
    };
    const transformLng = (x, y) => {
        let r = 300 + x + 2 * y + 0.1 * x * x + 0.1 * x * y + 0.1 * Math.sqrt(Math.abs(x));
        r += (20 * Math.sin(6 * x * PI) + 20 * Math.sin(2 * x * PI)) * 2 / 3;
        r += (20 * Math.sin(x * PI) + 40 * Math.sin(x / 3 * PI)) * 2 / 3;
        r += (150 * Math.sin(x / 12 * PI) + 300 * Math.sin(x / 30 * PI)) * 2 / 3;
        return r;
    };
    let dLat = transformLat(lng - 105.0, lat - 35.0);
    let dLng = transformLng(lng - 105.0, lat - 35.0);
    const radLat = lat / 180.0 * PI;
    let magic = Math.sin(radLat);
    magic = 1 - ee * magic * magic;
    const sqrtMagic = Math.sqrt(magic);
    dLat = (dLat * 180.0) / ((a * (1 - ee)) / (magic * sqrtMagic) * PI);
    dLng = (dLng * 180.0) / (a / sqrtMagic * Math.cos(radLat) * PI);
    return [lng + dLng, lat + dLat];
}

export function pointFrom(record) {
    const point = record?.location ?? record;
    if (!point || !Number.isFinite(point.latitude) || !Number.isFinite(point.longitude)
        || Math.abs(point.latitude) > 90 || Math.abs(point.longitude) > 180) return null;
    if (point.crs) return point;
    return { latitude: point.latitude, longitude: point.longitude, crs: 'WGS84', source: 'legacy',
        accuracy_m: point.location_accuracy > 0 ? point.location_accuracy : undefined };
}

function mapCoordinates(point) {
    return point.crs === 'GCJ02' ? [point.longitude, point.latitude] : wgs84ToGcj02(point.latitude, point.longitude);
}

export function locationUpload(point) {
    let [longitude, latitude] = [point.longitude, point.latitude];
    if (point.crs === 'GCJ02') {
        for (let i = 0; i < 4; i++) {
            const shifted = wgs84ToGcj02(latitude, longitude);
            longitude += point.longitude - shifted[0];
            latitude += point.latitude - shifted[1];
        }
    }
    return { location: point, latitude, longitude, location_accuracy: point.accuracy_m };
}

export function locationSummary(point) {
    const coords = `${point.latitude.toFixed(6)}, ${point.longitude.toFixed(6)} · ${point.crs}`;
    const detail = point.source === 'manual' ? '手动选点' : point.source === 'legacy' ? '历史定位'
        : Number.isFinite(point.accuracy_m) ? `误差约 ${Math.round(point.accuracy_m)} 米` : '';
    return detail ? `${coords} · ${detail}` : coords;
}

let sdkPromise;
async function loadAmap() {
    if (sdkPromise) return sdkPromise;
    sdkPromise = (async () => {
        if (window.AMap?.Map) return window.AMap;
        const cfg = await api('/map/config');
        if (!cfg.amap_key) throw new Error('本站尚未启用高德地图。');
        if (cfg.amap_service_host) {
            window._AMapSecurityConfig = { serviceHost: new URL(cfg.amap_service_host, window.location.origin).href };
        }
        await new Promise((resolve, reject) => {
            const script = document.createElement('script');
            const timer = setTimeout(fail, 12000);
            function fail() {
                clearTimeout(timer);
                script.remove();
                reject(new Error('高德地图加载失败，请检查网络后重试。'));
            }
            script.referrerPolicy = 'origin';
            script.src = `https://webapi.amap.com/maps?v=2.0&key=${encodeURIComponent(cfg.amap_key)}&plugin=AMap.Scale`;
            script.async = true;
            script.onload = () => { clearTimeout(timer); resolve(); };
            script.onerror = fail;
            document.head.appendChild(script);
        });
        if (!window.AMap?.Map) throw new Error('高德地图初始化失败。');
        return window.AMap;
    })().catch(error => {
        sdkPromise = null;
        throw error;
    });
    return sdkPromise;
}

export function watchFixes(onFix, onError = () => {}) {
    if (!navigator.geolocation) {
        onError(new Error('此浏览器无法提供当前位置。'));
        return () => {};
    }
    const watch = navigator.geolocation.watchPosition(({ coords, timestamp }) => {
        if (!(coords.accuracy > 0 && coords.accuracy <= 10000)) return;
        onFix({
            latitude: coords.latitude, longitude: coords.longitude, accuracy_m: coords.accuracy,
            crs: 'WGS84', source: 'browser', measured_at: new Date(timestamp).toISOString(),
        });
    }, onError, { enableHighAccuracy: true, maximumAge: 0, timeout: 12000 });
    return () => navigator.geolocation.clearWatch(watch);
}

export function bestAt(samples, time) {
    return samples.filter(({ accuracy_m, measured_at }) => {
        const delta = time - Date.parse(measured_at);
        return accuracy_m <= 20 && delta >= 0 && delta <= 5000;
    }).sort((a, b) => a.accuracy_m - b.accuracy_m)[0] ?? null;
}

export function locateAccurate({ signal, precise = true } = {}) {
    return new Promise((resolve, reject) => {
        let stop = () => {};
        function finish(value, error) {
            clearTimeout(timer);
            stop();
            signal?.removeEventListener('abort', abort);
            if (error) reject(error);
            else resolve(value);
        }
        const abort = () => finish(null, new DOMException('已取消定位。', 'AbortError'));
        const timer = setTimeout(() => finish(null, new Error('暂时无法取得精确位置。')), 12000);
        if (signal?.aborted) return abort();
        signal?.addEventListener('abort', abort, { once: true });
        stop = watchFixes(point => {
            if (!precise || bestAt([point], Date.now())) finish(point);
        }, error => {
            if (error.code !== 3) finish(null, error);
        });
    });
}

function mapSurface() {
    return '<div class="observation-map" aria-label="高德地图"></div><p class="hint map-message" role="status">正在加载高德地图…</p>';
}

async function initializeMap(root, center, zoom, alive) {
    const container = root.querySelector('.observation-map');
    const message = root.querySelector('.map-message');
    try {
        const AMap = await loadAmap();
        if (!alive() || !container.isConnected) return null;
        const map = new AMap.Map(container, { center, zoom, viewMode: '2D', resizeEnable: true, touchZoom: true });
        if (AMap.Scale) map.addControl(new AMap.Scale());
        message.textContent = '';
        return { AMap, map };
    } catch (error) {
        if (alive() && container.isConnected) {
            message.textContent = error.message;
            container.hidden = true;
        }
        return null;
    }
}

export function campusMapPage(main) {
    main.innerHTML = `<div class="journal-layout campus-main-map">${back('#home', '返回首页')}
        ${head('校园地图', '', '<button class="btn light" type="button" data-locate>我的位置</button>')}${mapSurface()}</div>`;
    const root = main.querySelector('.campus-main-map');
    const locate = root.querySelector('[data-locate]');
    const request = new AbortController();
    let map, dot, disposed = false;
    locate.disabled = true;
    initializeMap(root, campusCenter, 16, () => !disposed).then(result => {
        if (!result || disposed) return;
        map = result.map;
        locate.disabled = false;
        locate.onclick = () => busy(locate, async () => {
            const message = root.querySelector('.map-message');
            message.textContent = '正在定位…';
            try {
                const point = await locateAccurate({ signal: request.signal, precise: false });
                if (disposed) return;
                const center = mapCoordinates(point);
                dot?.setMap(null);
                dot = new result.AMap.CircleMarker({ center, radius: 7, fillColor: '#287acd',
                    fillOpacity: 1, strokeColor: '#fff', strokeWeight: 2, map });
                map.setZoomAndCenter(18, center);
                message.textContent = `定位误差约 ${Math.round(point.accuracy_m)} 米`;
            } catch (error) {
                if (!disposed) message.textContent = error.code === 1 ? '请允许浏览器使用位置。' : '暂时无法取得当前位置。';
            }
        });
    });
    return () => { disposed = true; request.abort(); map?.destroy(); };
}

export function sightingMapMarkup(record) {
    const point = pointFrom(record);
    return point ? `<div class="sighting-map"><p class="hint">${esc(locationSummary(point))}</p>
        ${mapSurface()}<button type="button" class="btn light" data-recenter hidden>回到目击点</button></div>` : '';
}

export function mountSightingMap(root, record) {
    const point = pointFrom(record);
    if (!root || !point) return () => {};
    const center = mapCoordinates(point);
    let map, disposed = false;
    initializeMap(root, center, 18, () => !disposed).then(async result => {
        if (!result || disposed) return;
        map = result.map;
        const { AMap } = result;
        map.add(new AMap.Marker({ position: center, title: '目击位置' }));
        const recenter = root.querySelector('[data-recenter]');
        recenter.hidden = false;
        recenter.onclick = () => map.setZoomAndCenter(18, center);
        const data = await api('/map/places').catch(() => null);
        if (disposed || !root.isConnected || typeof AMap.Text !== 'function') return;
        const labels = (data?.places || []).filter(place => Math.abs(place.longitude - center[0]) < .0025 && Math.abs(place.latitude - center[1]) < .002)
            .map(place => new AMap.Text({
                text: esc(place.name + (place.estimated ? '（参考）' : '')), position: [place.longitude, place.latitude],
                style: { 'font-size': '11px', 'border': 'none', padding: '1px 3px', color: '#224c37' }
            }));
        if (!labels.length) return;
        const labelVisibility = () => labels.forEach(label => map.getZoom() >= 17 ? label.show() : label.hide());
        map.add(labels);
        labelVisibility();
        map.on('zoomend', labelVisibility);
    });
    return () => { disposed = true; map?.destroy(); };
}

export function chooseMapPoint(initial, onSelect) {
    const dialog = document.createElement('dialog');
    dialog.className = 'record-preview place-picker';
    dialog.innerHTML = `<h2>选择目击位置</h2><p>拖动地图，把目击位置对准中心。</p>
        <div class="pick-map">${mapSurface()}<span aria-hidden="true">＋</span></div>
        <div class="actions"><button type="button" class="btn" data-select disabled>采用中心位置</button>
        <button type="button" class="btn light" data-close>取消</button></div>`;
    document.body.appendChild(dialog);
    dialog.showModal();
    let map, disposed = false;
    const close = () => {
        if (disposed) return;
        disposed = true;
        map?.destroy();
        dialog.close();
        dialog.remove();
    };
    dialog.querySelector('[data-close]').onclick = close;
    dialog.addEventListener('close', close);
    initializeMap(dialog, initial ? mapCoordinates(initial) : campusCenter, 18, () => !disposed).then(result => {
        if (!result || disposed) return;
        map = result.map;
        const select = dialog.querySelector('[data-select]');
        select.disabled = false;
        select.onclick = () => {
            const center = map.getCenter();
            close();
            onSelect({ latitude: center.getLat(), longitude: center.getLng(), crs: 'GCJ02', source: 'manual' });
        };
    });
    return close;
}
