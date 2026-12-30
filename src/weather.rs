//! Weather widget (v2.0.11 patch): location from IP geolocation
//! (ipwho.is, falling back to ipapi.co — both free, no key,
//! CORS-open) or a manual city/ZIP override resolved through
//! Open-Meteo geocoding; conditions from Open-Meteo (free,
//! no key). All fetching runs on a background thread; this
//! module only parses and fetches, never touches the UI.

use serde::{Deserialize, Serialize};
use serde_json::Value;

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Condition {
    Clear,
    PartlyCloudy,
    Cloudy,
    Fog,
    Drizzle,
    Rain,
    Snow,
    Storm,
}

/// WMO weather-code mapping (Open-Meteo `weather_code`).
pub fn condition_for_code(code: i64) -> (Condition, &'static str) {
    match code {
        0 => (Condition::Clear, "Clear"),
        1 => (Condition::PartlyCloudy, "Mainly clear"),
        2 => (Condition::PartlyCloudy, "Partly cloudy"),
        3 => (Condition::Cloudy, "Overcast"),
        45 | 48 => (Condition::Fog, "Fog"),
        51 | 53 | 55 => (Condition::Drizzle, "Drizzle"),
        56 | 57 => (Condition::Drizzle, "Freezing drizzle"),
        61 => (Condition::Rain, "Light rain"),
        63 => (Condition::Rain, "Rain"),
        65 => (Condition::Rain, "Heavy rain"),
        66 | 67 => (Condition::Rain, "Freezing rain"),
        71 => (Condition::Snow, "Light snow"),
        73 => (Condition::Snow, "Snow"),
        75 => (Condition::Snow, "Heavy snow"),
        77 => (Condition::Snow, "Snow grains"),
        80 => (Condition::Rain, "Light showers"),
        81 => (Condition::Rain, "Showers"),
        82 => (Condition::Rain, "Violent showers"),
        85 | 86 => (Condition::Snow, "Snow showers"),
        95 => (Condition::Storm, "Thunderstorm"),
        96 | 99 => (Condition::Storm, "Thunderstorm with hail"),
        _ => (Condition::Cloudy, "Unknown"),
    }
}

#[derive(Clone, Serialize, Deserialize, Default, Debug, PartialEq)]
pub struct HourPoint {
    pub time: String, // "2026-12-15T14:00" local to the location
    pub temp_f: f64,
    pub code: i64,
    /// Open-Meteo hourly `is_day` for this hour. `None` only in
    /// caches written before this field existed.
    #[serde(default)]
    pub is_day: Option<bool>,
}

impl HourPoint {
    /// Whether this hour's icon should be the day variant.
    /// Legacy caches without `is_day` fall back to a rough
    /// local-hour window until the next refresh replaces them.
    pub fn is_day(&self) -> bool {
        if let Some(d) = self.is_day {
            return d;
        }
        let hour: i64 = self
            .time
            .split('T')
            .nth(1)
            .and_then(|t| t.split(':').next())
            .and_then(|h| h.parse().ok())
            .unwrap_or(12);
        (7..18).contains(&hour)
    }
}

#[derive(Clone, Serialize, Deserialize, Default, Debug, PartialEq)]
pub struct DayPoint {
    pub date: String, // "2026-12-15"
    pub code: i64,
    pub high_f: f64,
    pub low_f: f64,
}

/// One fetched reading; persisted as the cache so the tile
/// shows the last known weather immediately (and offline).
#[derive(Clone, Serialize, Deserialize, Default, Debug, PartialEq)]
pub struct WeatherReading {
    pub place: String,
    pub latitude: f64,
    pub longitude: f64,
    pub temp_f: f64,
    pub feels_f: f64,
    pub humidity: f64,
    pub wind_mph: f64,
    pub code: i64,
    pub is_day: bool,
    pub high_f: f64,
    pub low_f: f64,
    #[serde(default)]
    pub hourly: Vec<HourPoint>,
    #[serde(default)]
    pub daily: Vec<DayPoint>,
    /// Unix ms when fetched (staleness display).
    pub fetched_ms: i64,
}

#[derive(Clone, Debug, PartialEq)]
pub struct Place {
    pub label: String,
    pub latitude: f64,
    pub longitude: f64,
}

fn f64_at(v: &Value, key: &str) -> Option<f64> {
    v.get(key).and_then(|x| x.as_f64())
}

/// ipwho.is shape: {success, city, region, latitude, longitude}.
pub fn parse_ipwho(json: &Value) -> Result<Place, String> {
    if json.get("success").and_then(|v| v.as_bool()) == Some(false) {
        return Err("IP location lookup failed".into());
    }
    let lat = f64_at(json, "latitude").ok_or("IP location lookup failed")?;
    let lon = f64_at(json, "longitude").ok_or("IP location lookup failed")?;
    let city = json.get("city").and_then(|v| v.as_str()).unwrap_or("");
    let region = json
        .get("region_code")
        .or_else(|| json.get("region"))
        .and_then(|v| v.as_str())
        .unwrap_or("");
    Ok(Place {
        label: join_place(city, region),
        latitude: lat,
        longitude: lon,
    })
}

/// ipapi.co shape: {city, region_code, latitude, longitude} or
/// {error:true, reason:"RateLimited"}.
pub fn parse_ipapi(json: &Value) -> Result<Place, String> {
    if json.get("error").and_then(|v| v.as_bool()) == Some(true) {
        return Err("IP location lookup was rate-limited".into());
    }
    let lat = f64_at(json, "latitude").ok_or("IP location lookup failed")?;
    let lon = f64_at(json, "longitude").ok_or("IP location lookup failed")?;
    let city = json.get("city").and_then(|v| v.as_str()).unwrap_or("");
    let region = json
        .get("region_code")
        .or_else(|| json.get("region"))
        .and_then(|v| v.as_str())
        .unwrap_or("");
    Ok(Place {
        label: join_place(city, region),
        latitude: lat,
        longitude: lon,
    })
}

fn join_place(city: &str, region: &str) -> String {
    match (city.is_empty(), region.is_empty()) {
        (false, false) => format!("{city}, {region}"),
        (false, true) => city.to_string(),
        (true, false) => region.to_string(),
        (true, true) => "Current location".to_string(),
    }
}

/// Open-Meteo geocoding shape: {results:[{name, admin1,
/// latitude, longitude, ...}]}. First result wins.
pub fn parse_geocoding(json: &Value) -> Result<Place, String> {
    let first = json
        .get("results")
        .and_then(|v| v.as_array())
        .and_then(|a| a.first())
        .ok_or("Location not found — try a city name or ZIP code")?;
    let lat = f64_at(first, "latitude").ok_or("Location not found")?;
    let lon = f64_at(first, "longitude").ok_or("Location not found")?;
    let name = first.get("name").and_then(|v| v.as_str()).unwrap_or("");
    let admin = first.get("admin1").and_then(|v| v.as_str()).unwrap_or("");
    Ok(Place {
        label: join_place(name, admin),
        latitude: lat,
        longitude: lon,
    })
}

pub fn forecast_url(lat: f64, lon: f64) -> String {
    format!(
        "https://api.open-meteo.com/v1/forecast?latitude={lat:.4}&longitude={lon:.4}\
         &current=temperature_2m,relative_humidity_2m,apparent_temperature,is_day,weather_code,wind_speed_10m\
         &hourly=temperature_2m,weather_code,is_day\
         &daily=weather_code,temperature_2m_max,temperature_2m_min,sunrise,sunset\
         &temperature_unit=fahrenheit&wind_speed_unit=mph&timezone=auto&forecast_days=5"
    )
}

pub fn geocoding_url(query: &str) -> String {
    format!(
        "https://geocoding-api.open-meteo.com/v1/search?name={}&count=1&language=en&format=json",
        pct_encode(query)
    )
}

fn pct_encode(s: &str) -> String {
    let mut out = String::new();
    for b in s.bytes() {
        match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => {
                out.push(b as char)
            }
            _ => out.push_str(&format!("%{b:02X}")),
        }
    }
    out
}

/// Parse an Open-Meteo forecast response into a reading.
/// Hourly keeps the next 8 hours from the current hour onward.
pub fn parse_forecast(json: &Value, place: &Place, fetched_ms: i64) -> Result<WeatherReading, String> {
    let cur = json.get("current").ok_or("Weather service returned no current conditions")?;
    let temp_f = f64_at(cur, "temperature_2m").ok_or("Weather service returned no temperature")?;
    let code = cur.get("weather_code").and_then(|v| v.as_i64()).unwrap_or(-1);
    let cur_time = cur.get("time").and_then(|v| v.as_str()).unwrap_or("");
    let daily = json.get("daily");
    let day_arr = |key: &str| -> Vec<Value> {
        daily
            .and_then(|d| d.get(key))
            .and_then(|v| v.as_array())
            .cloned()
            .unwrap_or_default()
    };
    let dates = day_arr("time");
    let codes = day_arr("weather_code");
    let highs = day_arr("temperature_2m_max");
    let lows = day_arr("temperature_2m_min");
    let mut days: Vec<DayPoint> = Vec::new();
    for i in 0..dates.len().min(5) {
        days.push(DayPoint {
            date: dates[i].as_str().unwrap_or("").to_string(),
            code: codes.get(i).and_then(|v| v.as_i64()).unwrap_or(-1),
            high_f: highs.get(i).and_then(|v| v.as_f64()).unwrap_or(temp_f),
            low_f: lows.get(i).and_then(|v| v.as_f64()).unwrap_or(temp_f),
        });
    }
    let hourly = json.get("hourly");
    let h_arr = |key: &str| -> Vec<Value> {
        hourly
            .and_then(|h| h.get(key))
            .and_then(|v| v.as_array())
            .cloned()
            .unwrap_or_default()
    };
    let h_times = h_arr("time");
    let h_temps = h_arr("temperature_2m");
    let h_codes = h_arr("weather_code");
    let h_is_day = h_arr("is_day");
    let sunrises = day_arr("sunrise");
    let sunsets = day_arr("sunset");
    // Start at the current hour (times are ISO local strings,
    // lexicographic order = chronological order).
    let cur_hour = cur_time.get(..13).unwrap_or(cur_time);
    let start = h_times
        .iter()
        .position(|t| t.as_str().unwrap_or("").get(..13).unwrap_or("") >= cur_hour)
        .unwrap_or(0);
    let mut hours: Vec<HourPoint> = Vec::new();
    for i in start..(start + 8).min(h_times.len()) {
        if let Some(t) = h_temps.get(i).and_then(|v| v.as_f64()) {
            let time = h_times[i].as_str().unwrap_or("").to_string();
            // Prefer the API's per-hour is_day; if absent, derive
            // it from that date's sunrise/sunset (ISO local strings
            // compare lexicographically).
            let is_day = match h_is_day.get(i).and_then(|v| v.as_i64()) {
                Some(v) => Some(v != 0),
                None => {
                    let date = time.get(..10).unwrap_or("");
                    let idx = dates.iter().position(|d| d.as_str() == Some(date));
                    match idx {
                        Some(di) => {
                            let rise = sunrises.get(di).and_then(|v| v.as_str()).unwrap_or("");
                            let set = sunsets.get(di).and_then(|v| v.as_str()).unwrap_or("");
                            if rise.is_empty() || set.is_empty() {
                                None
                            } else {
                                Some(time.as_str() >= rise && time.as_str() < set)
                            }
                        }
                        None => None,
                    }
                }
            };
            hours.push(HourPoint {
                time,
                temp_f: t,
                code: h_codes.get(i).and_then(|v| v.as_i64()).unwrap_or(-1),
                is_day,
            });
        }
    }
    Ok(WeatherReading {
        place: place.label.clone(),
        latitude: place.latitude,
        longitude: place.longitude,
        temp_f,
        feels_f: f64_at(cur, "apparent_temperature").unwrap_or(temp_f),
        humidity: f64_at(cur, "relative_humidity_2m").unwrap_or(0.0),
        wind_mph: f64_at(cur, "wind_speed_10m").unwrap_or(0.0),
        code,
        is_day: cur.get("is_day").and_then(|v| v.as_i64()).unwrap_or(1) != 0,
        high_f: days.first().map(|d| d.high_f).unwrap_or(temp_f),
        low_f: days.first().map(|d| d.low_f).unwrap_or(temp_f),
        hourly: hours,
        daily: days,
        fetched_ms,
    })
}

fn get_json(client: &reqwest::blocking::Client, url: &str) -> Result<Value, String> {
    let resp = client
        .get(url)
        .header("User-Agent", "Homestead/2.0.11")
        .send()
        // without_url: reqwest errors embed the full URL,
        // whose query carries latitude/longitude — that
        // leaked coordinates into the diagnostics log.
        .map_err(|e| format!(
            "Weather request failed: {}", e.without_url()))?;
    let status = resp.status();
    let text = resp
        .text()
        .map_err(|e| format!(
            "Weather request failed: {}", e.without_url()))?;
    let json: Value = serde_json::from_str(&text)
        .map_err(|_| format!("Weather service returned an unreadable response (HTTP {status})"))?;
    if !status.is_success() && json.get("error").is_none() {
        return Err(format!("Weather service error (HTTP {status})"));
    }
    Ok(json)
}

/// Resolve the place: manual override via Open-Meteo geocoding,
/// else IP geolocation (ipwho.is, then ipapi.co fallback).
pub fn resolve_place(
    client: &reqwest::blocking::Client,
    location_override: &str,
) -> Result<Place, String> {
    let q = location_override.trim();
    if !q.is_empty() {
        // "lat, lon" typed directly is honoured as-is.
        if let Some((a, b)) = q.split_once(',') {
            if let (Ok(lat), Ok(lon)) = (a.trim().parse::<f64>(), b.trim().parse::<f64>()) {
                if (-90.0..=90.0).contains(&lat) && (-180.0..=180.0).contains(&lon) {
                    return Ok(Place {
                        label: format!("{lat:.2}, {lon:.2}"),
                        latitude: lat,
                        longitude: lon,
                    });
                }
            }
        }
        let json = get_json(client, &geocoding_url(q))?;
        return parse_geocoding(&json);
    }
    match get_json(client, "https://ipwho.is/").and_then(|j| parse_ipwho(&j)) {
        Ok(place) => Ok(place),
        Err(first) => match get_json(client, "https://ipapi.co/json/").and_then(|j| parse_ipapi(&j)) {
            Ok(place) => Ok(place),
            Err(_) => Err(first),
        },
    }
}

pub fn fetch_weather(
    client: &reqwest::blocking::Client,
    location_override: &str,
    fetched_ms: i64,
) -> Result<WeatherReading, String> {
    let place = resolve_place(client, location_override)?;
    let json = get_json(client, &forecast_url(place.latitude, place.longitude))?;
    parse_forecast(&json, &place, fetched_ms)
}

/// "2 PM" from an ISO local time "2026-12-15T14:00".
pub fn hour_label(iso: &str) -> String {
    let hour: i64 = iso
        .split('T')
        .nth(1)
        .and_then(|t| t.split(':').next())
        .and_then(|h| h.parse().ok())
        .unwrap_or(0);
    match hour {
        0 => "12 AM".into(),
        1..=11 => format!("{hour} AM"),
        12 => "12 PM".into(),
        _ => format!("{} PM", hour - 12),
    }
}

/// "Tue" from an ISO date "2026-12-15" (weekday computed, no
/// timezone involved — the date is already location-local).
pub fn weekday_label(iso_date: &str) -> String {
    let parts: Vec<i64> = iso_date.split('-').filter_map(|p| p.parse().ok()).collect();
    if parts.len() != 3 {
        return String::new();
    }
    // Days since civil epoch (Howard Hinnant's algorithm);
    // 1970-01-01 was a Thursday.
    let (mut y, m, d) = (parts[0], parts[1], parts[2]);
    if m <= 2 {
        y -= 1;
    }
    let era = if y >= 0 { y } else { y - 399 } / 400;
    let yoe = y - era * 400;
    let mp = (m + 9) % 12;
    let doy = (153 * mp + 2) / 5 + d - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    let days = era * 146097 + doe - 719468;
    let wd = (days + 4).rem_euclid(7); // 0 = Sunday
    ["Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat"][wd as usize].to_string()
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn wmo_mapping() {
        assert_eq!(condition_for_code(0).0, Condition::Clear);
        assert_eq!(condition_for_code(2).0, Condition::PartlyCloudy);
        assert_eq!(condition_for_code(3).0, Condition::Cloudy);
        assert_eq!(condition_for_code(45).0, Condition::Fog);
        assert_eq!(condition_for_code(53).0, Condition::Drizzle);
        assert_eq!(condition_for_code(63).0, Condition::Rain);
        assert_eq!(condition_for_code(73).0, Condition::Snow);
        assert_eq!(condition_for_code(95).0, Condition::Storm);
        assert_eq!(condition_for_code(99).1, "Thunderstorm with hail");
        assert_eq!(condition_for_code(-1).1, "Unknown");
    }

    #[test]
    fn parse_ip_places() {
        let p = parse_ipwho(&json!({"success":true,"city":"Richmond","region_code":"VA","latitude":37.54,"longitude":-77.43})).unwrap();
        assert_eq!(p.label, "Richmond, VA");
        assert!((p.latitude - 37.54).abs() < 1e-9);
        assert!(parse_ipwho(&json!({"success":false})).is_err());
        let p2 = parse_ipapi(&json!({"city":"Chester","region_code":"VA","latitude":37.35,"longitude":-77.44})).unwrap();
        assert_eq!(p2.label, "Chester, VA");
        assert!(parse_ipapi(&json!({"error":true,"reason":"RateLimited"})).is_err());
    }

    #[test]
    fn parse_geocoding_first_result() {
        let p = parse_geocoding(&json!({"results":[{"name":"Richmond","admin1":"Virginia","latitude":37.55,"longitude":-77.46}]})).unwrap();
        assert_eq!(p.label, "Richmond, Virginia");
        assert!(parse_geocoding(&json!({})).is_err());
    }

    #[test]
    fn parse_forecast_fixture() {
        let place = Place { label: "Richmond, VA".into(), latitude: 37.54, longitude: -77.43 };
        let json = json!({
            "current": {"time":"2026-12-15T14:30","temperature_2m":48.2,"relative_humidity_2m":61,
                        "apparent_temperature":44.9,"is_day":1,"weather_code":2,"wind_speed_10m":9.4},
            "hourly": {"time":["2026-12-15T13:00","2026-12-15T14:00","2026-12-15T17:00","2026-12-15T18:00"],
                       "temperature_2m":[47.0,48.0,49.0,48.5],"weather_code":[3,2,0,0],
                       "is_day":[1,1,0,0]},
            "daily": {"time":["2026-12-15","2026-12-16"],"weather_code":[2,61],
                      "temperature_2m_max":[52.0,55.0],"temperature_2m_min":[38.0,41.0],
                      "sunrise":["2026-12-15T07:20","2026-12-16T07:21"],
                      "sunset":["2026-12-15T16:55","2026-12-16T16:56"]}
        });
        let r = parse_forecast(&json, &place, 123).unwrap();
        assert_eq!(r.place, "Richmond, VA");
        assert_eq!(r.temp_f, 48.2);
        assert_eq!(r.feels_f, 44.9);
        assert_eq!(r.humidity, 61.0);
        assert_eq!(r.wind_mph, 9.4);
        assert_eq!(r.code, 2);
        assert!(r.is_day);
        assert_eq!(r.high_f, 52.0);
        assert_eq!(r.low_f, 38.0);
        // Hourly starts at the current hour (14:00), not 13:00.
        assert_eq!(r.hourly.len(), 3);
        assert_eq!(r.hourly[0].time, "2026-12-15T14:00");
        // Per-hour is_day: afternoon is day, evening hours night
        // (the field bug showed suns at 6-9 PM).
        assert!(r.hourly[0].is_day());
        assert!(!r.hourly[1].is_day());
        assert!(!r.hourly[2].is_day());
        assert_eq!(r.daily.len(), 2);
        assert_eq!(r.fetched_ms, 123);
        // Roundtrip through serde (the persisted cache shape).
        let back: WeatherReading =
            serde_json::from_str(&serde_json::to_string(&r).unwrap()).unwrap();
        assert_eq!(back, r);
    }

    #[test]
    fn hourly_is_day_fallbacks() {
        let place = Place { label: "Richmond, VA".into(), latitude: 37.54, longitude: -77.43 };
        // No hourly is_day array: derive from sunrise/sunset.
        let json = json!({
            "current": {"time":"2026-12-15T16:30","temperature_2m":40.0,"is_day":1,"weather_code":0},
            "hourly": {"time":["2026-12-15T16:00","2026-12-15T17:00","2026-12-15T18:00"],
                       "temperature_2m":[41.0,40.0,39.0],"weather_code":[0,0,0]},
            "daily": {"time":["2026-12-15"],"weather_code":[0],
                      "temperature_2m_max":[47.0],"temperature_2m_min":[33.0],
                      "sunrise":["2026-12-15T07:20"],"sunset":["2026-12-15T16:55"]}
        });
        let r = parse_forecast(&json, &place, 1).unwrap();
        assert!(r.hourly[0].is_day());
        assert!(!r.hourly[1].is_day());
        assert!(!r.hourly[2].is_day());
        // Legacy cache point (no is_day field at all).
        let legacy: HourPoint = serde_json::from_str(
            r#"{"time":"2026-12-15T19:00","temp_f":39.0,"code":0}"#,
        )
        .unwrap();
        assert!(!legacy.is_day());
        let legacy_day: HourPoint = serde_json::from_str(
            r#"{"time":"2026-12-15T12:00","temp_f":45.0,"code":0}"#,
        )
        .unwrap();
        assert!(legacy_day.is_day());
        // Forecast URL asks for the per-hour flag.
        assert!(forecast_url(37.54, -77.43).contains("hourly=temperature_2m,weather_code,is_day"));
    }

    #[test]
    fn labels() {
        assert_eq!(hour_label("2026-12-15T00:00"), "12 AM");
        assert_eq!(hour_label("2026-12-15T09:00"), "9 AM");
        assert_eq!(hour_label("2026-12-15T12:00"), "12 PM");
        assert_eq!(hour_label("2026-12-15T14:00"), "2 PM");
        assert_eq!(weekday_label("2026-12-15"), "Tue");
        assert_eq!(weekday_label("2026-12-20"), "Sun");
    }
}
