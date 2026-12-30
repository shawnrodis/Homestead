use super::*;
use serde_json::json;

#[test]
fn fields_parsing_basic_by_default() {
    // Old Companion / no fields: basic only, payload shape
    // unchanged, no group demanded.
    assert_eq!(parse_fields(&json!({})), BASIC_BIT);
    assert_eq!(parse_fields(&json!({"fields": "basic"})), BASIC_BIT);
    assert_eq!(parse_fields(&json!({"fields": null})), BASIC_BIT);
    assert_eq!(parse_fields(&json!({"fields": "all"})), ALL_MASK);
    assert_eq!(parse_fields(&json!({"fields": ["cpu", "sensors"]})),
        BASIC_BIT | group_bit("cpu").unwrap()
            | group_bit("sensors").unwrap());
    assert_eq!(parse_fields(&json!({"fields": "cpu,gpu"})),
        BASIC_BIT | group_bit("cpu").unwrap()
            | group_bit("gpu").unwrap());
    // Unknown names ignored, never an error.
    assert_eq!(parse_fields(&json!({"fields": ["nope"]})),
        BASIC_BIT);
    assert_eq!(fields_echo(BASIC_BIT), vec!["basic"]);
}

#[test]
fn demand_window_gates_groups() {
    assert!(!demanded_at(0, 200_000));
    assert!(demanded_at(190_000, 200_000));
    // 90 s silence lease: a 60 s polling gap (bursty
    // Companion) must not stop the group; 90 s does.
    assert!(demanded_at(140_000, 200_000));
    assert!(demanded_at(110_001, 200_000));
    assert!(!demanded_at(110_000, 200_000));
    // Cadence table bounds every group.
    assert_eq!(GROUP_CADENCE_MS.len(), GROUPS.len());
    assert!(GROUP_CADENCE_MS.iter().all(|c| *c >= 1000));
}

#[test]
fn detail_payload_only_asked_groups() {
    // Seed cache directly: asked group present, unasked
    // group absent even though sampled earlier.
    {
        let mut cache = detail_cache().write().unwrap();
        cache.insert("cpu", (json!({"model": "X"}), 123));
        cache.insert("sensors", (json!({"sensors": []}), 123));
    }
    let mask = BASIC_BIT | group_bit("cpu").unwrap();
    let detail = detail_json(mask);
    assert!(detail.get("cpu").is_some());
    assert!(detail.get("sensors").is_none());
    assert_eq!(detail["cpu"]["sampled_ms"], json!(123));
    // Basic mask: no detail groups at all.
    assert_eq!(detail_json(BASIC_BIT), json!({}));
}

#[test]
fn filter_empty_hides_unavailable() {
    let v = filter_empty(json!({
        "a": null, "b": "", "c": [], "d": {"e": null},
        "f": 1, "g": [{"h": null, "i": 2}],
    }));
    assert_eq!(v, json!({"f": 1, "g": [{"i": 2}]}));
}

#[test]
fn allowance_component_sum_desktop() {
    // Shawn's desktop class: 2x16GB DIMMs, NVMe + SATA SSD,
    // 4 fans counted.
    let inv = Inventory {
        class: "desktop",
        cpu_model: Some("AMD Ryzen 9 5900X".into()),
        ram_modules: vec![(16.0, Some(3600.0)), (16.0, Some(3600.0))],
        ram_total_gb: Some(32.0),
        drives: vec!["SSD NVMe Samsung".into(),
                     "SSD SATA Crucial".into()],
        fan_count: Some(4),
        display_w: None,
    };
    let (ram, storage, fans, board, usb, _disp, eff) =
        allowance_from_inventory(&inv);
    assert_eq!(ram, 6.0);
    assert_eq!(storage, 4.0);
    assert_eq!(fans, 6.0);
    assert_eq!(board, 16.0);
    assert_eq!(usb, 5.0);
    assert_eq!(eff, 0.88);
    // Total allowance 37 W vs old flat 45 W.
    assert_eq!(ram + storage + fans + board + usb, 37.0);
}

#[test]
fn allowance_mini_and_laptop() {
    let mini = Inventory {
        class: "mini",
        cpu_model: Some("Intel N100".into()),
        ram_modules: vec![(16.0, None)],
        ram_total_gb: Some(16.0),
        drives: vec!["SSD NVMe".into()],
        fan_count: None,
        display_w: None,
    };
    let (ram, storage, fans, board, usb, _disp, eff) =
        allowance_from_inventory(&mini);
    assert_eq!((ram, storage, fans, board, usb), (3.0, 2.5, 1.5, 7.0, 2.0));
    assert_eq!(eff, 0.85);
    let mac = Inventory {
        class: "laptop",
        cpu_model: Some("Apple M1".into()),
        ram_modules: vec![],
        ram_total_gb: Some(16.0),
        drives: vec![],
        fan_count: Some(1),
        display_w: Some(5.0),
    };
    let (ram, storage, fans, board, usb, _disp, eff) =
        allowance_from_inventory(&mac);
    assert_eq!((ram, storage, fans, board, usb), (1.5, 2.5, 1.5, 5.0, 2.0));
    assert_eq!(eff, 0.90);
}

#[test]
fn tdp_table() {
    assert_eq!(cpu_tdp_w("AMD Ryzen 9 5900X 12-Core"), Some(105.0));
    assert_eq!(cpu_tdp_w("Intel(R) N100"), Some(6.0));
    assert_eq!(cpu_tdp_w("Apple M2"), Some(25.0));
    assert_eq!(cpu_tdp_w("Mystery CPU"), None);
}

#[test]
fn estimate_measured_plus_components() {
    let mut stats = crate::stats::PcStats::default();
    stats.cpu_watts = Some(44.0);
    stats.gpu_watts = Some(96.0);
    // Inventory cache may hold another test's data; assert
    // shape/math relation, not absolute class numbers.
    let est = estimate(&stats).unwrap();
    assert_eq!(est.cpu_source, "measured");
    assert_eq!(est.gpu_source, "measured");
    let expect = (140.0 + est.allowance_w) / est.efficiency;
    assert!((est.total_w - expect).abs() < 0.01);
    let b = est.breakdown_json();
    for k in ["ram_w", "storage_w", "fans_w", "board_w",
              "usb_other_w", "allowance_w", "efficiency",
              "cpu_source", "gpu_source", "class"] {
        assert!(b.get(k).is_some(), "missing {k}");
    }
}

#[test]
fn estimate_none_without_any_watts() {
    let stats = crate::stats::PcStats::default();
    assert!(estimate(&stats).is_none());
}

#[test]
fn classify_machine_battery_and_chassis() {
    use super::classify_machine;
    // Windows laptop by battery / chassis, desktop otherwise.
    assert_eq!(classify_machine(false, "intel core i7", "xps 15",
        "", true, &[], None), "laptop");
    assert_eq!(classify_machine(false, "intel core i7", "xps",
        "", false, &[9], None), "laptop");
    assert_eq!(classify_machine(false, "ryzen 9 5900x", "x570",
        "", false, &[3], None), "desktop");
    assert_eq!(classify_machine(false, "intel n100", "mini pc",
        "", false, &[], None), "mini");
    // Linux DMI chassis_type single value.
    assert_eq!(classify_machine(false, "intel core i5", "thinkpad",
        "", false, &[], Some(10)), "laptop");
    // Macs: MacBook/battery laptop, mini mini, iMac/Studio desktop.
    assert_eq!(classify_machine(true, "apple m1", "macbook pro",
        "MacBookPro18,3", true, &[], None), "laptop");
    assert_eq!(classify_machine(true, "apple m2", "mac mini",
        "Mac14,3", false, &[], None), "mini");
    assert_eq!(classify_machine(true, "apple m1", "imac",
        "iMac21,1", false, &[], None), "desktop");
    assert_eq!(classify_machine(true, "apple m2 ultra", "mac studio",
        "Mac14,14", false, &[], None), "desktop");
}

#[test]
fn inventory_disk_cache_roundtrip_and_ttl() {
    let inv = Inventory {
        class: "mini",
        cpu_model: Some("Intel N100".into()),
        ram_modules: vec![(16.0, Some(3200.0))],
        ram_total_gb: Some(16.0),
        drives: vec!["SSD NVMe Samsung".into()],
        fan_count: Some(1),
        display_w: None,
    };
    let v = inventory_to_json(&inv, 1_000_000);
    let (back, age) = inventory_from_json(&v, 1_000_600).unwrap();
    assert_eq!(age, 600);
    assert_eq!(back.class, "mini");
    assert_eq!(back.cpu_model.as_deref(), Some("Intel N100"));
    assert_eq!(back.ram_modules, vec![(16.0, Some(3200.0))]);
    assert_eq!(back.drives.len(), 1);
    assert_eq!(back.fan_count, Some(1));
    // Stale at exactly TTL, future-dated, corrupt, wrong
    // version/class all re-read instead of loading.
    assert!(inventory_from_json(&v, 1_000_000 + INVENTORY_TTL_SECS).is_none());
    assert!(inventory_from_json(&v, 999_999).is_none());
    assert!(inventory_from_json(&json!({"v": 2}), 1_000_000).is_none());
    assert!(inventory_from_json(&json!({}), 1_000_000).is_none());
    let mut bad = v.clone();
    bad["class"] = json!("mainframe");
    assert!(inventory_from_json(&bad, 1_000_100).is_none());
}

#[test]
fn sensor_catalog_flattens_basic_and_detail_generically() {
    let basic = json!({"sampled_ms": 1000, "cpu_pct": 42.0,
        "cpu_temp_c": 83.0, "cpu_package_temp_c": 83.0,
        "cpu_core_temp_c": 82.0, "cpu_tjmax_c": 105.0,
        "cpu_thermal_throttling": true,
        "cpu_thermal_throttling_log": true,
        "cpu_temp_source": "intel package dts msr (pawnio)",
        "cpu_temp_sampled_ms": 990,
        "gpu_temp_c": 61.0,
        "watts": {"cpu": 59.0, "gpu": 128.0,
                  "source": "measured"}});
    let detail = json!({
        "gpu": {"sampled_ms": 900, "temp_c": 61.0,
                "fan_pct": 40.0, "core_clock_mhz": 1800.0,
                "future_sensor_xyz": 3.5},
        "sensors": {"sampled_ms": 800, "sensors": [
            {"name": "CPU Core", "type": "Voltage",
             "value": 1.2, "hardware": "/amdcpu/0"},
            {"name": "Fan #1", "type": "Fan",
             "value": 900.0, "hardware": "/lpc/0"}]},
    });
    let cat = sensor_catalog(
        basic.as_object().unwrap(), &detail);
    let arr = cat.as_array().unwrap();
    let by_id = |id: &str| arr.iter()
        .find(|e| e["id"] == id).cloned();
    assert_eq!(by_id("cpu_temp_c").unwrap()["unit"], "°C");
    assert_eq!(by_id("cpu_temp_c").unwrap()["source"],
        "intel package dts msr (pawnio)");
    assert_eq!(by_id("cpu_package_temp_c").unwrap()["value"],
        83.0);
    assert_eq!(by_id("cpu_core_temp_c").unwrap()["value"],
        82.0);
    assert_eq!(by_id("cpu_tjmax_c").unwrap()["unit"], "°C");
    assert_eq!(by_id("cpu_thermal_throttling").unwrap()
        ["value"], 1.0);
    assert_eq!(by_id("cpu_thermal_throttling_log").unwrap()
        ["value"], 1.0);
    // Unknown throttling ships no entry (never a fake 0).
    let basic2 = json!({"sampled_ms": 1000,
                "cpu_thermal_throttling": null});
    let cat2 = sensor_catalog(
        basic2.as_object().unwrap(), &json!({}));
    assert!(cat2.as_array().unwrap().iter()
        .all(|e| e["id"] != "cpu_thermal_throttling"));
    // Per-GPU catalog entries (multi-GPU).
    let basic3 = json!({"sampled_ms": 1000,
        "gpu_temp_sampled_ms": 990,
        "gpus": [
            {"name": "Intel UHD", "vendor": "intel",
             "temp_c": 83.0, "mem_total_gb": 8.0,
             "temp_source": "intel-igpu/package-dts (proxy)"},
            {"name": "Intel Arc A770", "vendor": "intel",
             "temp_c": null, "mem_total_gb": 16.0,
             "temp_source": "unavailable"}]});
    let cat3 = sensor_catalog(
        basic3.as_object().unwrap(), &json!({}));
    let ids: Vec<&str> = cat3.as_array().unwrap().iter()
        .filter_map(|e| e["id"].as_str()).collect();
    assert!(ids.contains(&"gpu0.temp_c"), "{ids:?}");
    assert!(ids.contains(&"gpu1.mem_total_gb"), "{ids:?}");
    assert!(!ids.contains(&"gpu1.temp_c"), "{ids:?}");
    assert_eq!(by_id("watts.gpu").unwrap()["unit"], "W");
    assert_eq!(by_id("gpu.core_clock_mhz").unwrap()["unit"],
        "MHz");
    // Unknown future sensor still ships, unit blank.
    let future = by_id("gpu.future_sensor_xyz").unwrap();
    assert_eq!(future["value"], 3.5);
    assert_eq!(future["unit"], "");
    // Hardware-monitor entries keep name/type unit.
    assert!(arr.iter().any(|e| e["label"] == "CPU Core"
        && e["unit"] == "V"));
    assert!(arr.iter().any(|e| e["label"] == "Fan #1"
        && e["unit"] == "RPM"));
    // No duplicate ids.
    let mut ids: Vec<_> = arr.iter()
        .map(|e| e["id"].as_str().unwrap()).collect();
    ids.sort(); ids.dedup();
    assert_eq!(ids.len(), arr.len());
}
