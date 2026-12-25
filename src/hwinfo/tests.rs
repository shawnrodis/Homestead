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
    assert!(!demanded_at(0, 100_000));
    assert!(demanded_at(90_000, 100_000));
    assert!(!demanded_at(70_000, 100_000));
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
