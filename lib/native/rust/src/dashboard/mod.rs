use serde::{Deserialize, Serialize};
use std::collections::VecDeque;
use std::sync::{Mutex, OnceLock};

pub const DEFAULT_SPEED_CAPACITY: usize = 48;
pub const MAX_VALID_LATENCY_MS: i32 = 5_000;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub struct SpeedSample {
    pub download_bps: u64,
    pub upload_bps: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SpeedBufferSnapshot {
    pub samples: Vec<SpeedSample>,
    pub current_download_bps: u64,
    pub current_upload_bps: u64,
    pub peak_download_bps: u64,
    pub peak_upload_bps: u64,
    pub peak_bps: u64,
}

#[derive(Debug, Clone)]
pub struct SpeedRingBuffer {
    capacity: usize,
    samples: VecDeque<SpeedSample>,
}

impl SpeedRingBuffer {
    pub fn new(capacity: usize) -> Self {
        Self {
            capacity: capacity.max(2),
            samples: VecDeque::with_capacity(capacity.max(2)),
        }
    }

    pub fn push(&mut self, download_bps: u64, upload_bps: u64) -> SpeedBufferSnapshot {
        if self.samples.len() >= self.capacity {
            self.samples.pop_front();
        }
        self.samples.push_back(SpeedSample {
            download_bps,
            upload_bps,
        });
        self.snapshot()
    }

    pub fn reset(&mut self) {
        self.samples.clear();
    }

    pub fn snapshot(&self) -> SpeedBufferSnapshot {
        let mut peak_download_bps = 0u64;
        let mut peak_upload_bps = 0u64;
        for sample in &self.samples {
            if sample.download_bps > peak_download_bps {
                peak_download_bps = sample.download_bps;
            }
            if sample.upload_bps > peak_upload_bps {
                peak_upload_bps = sample.upload_bps;
            }
        }
        let last = self.samples.back().copied();
        SpeedBufferSnapshot {
            samples: self.samples.iter().copied().collect(),
            current_download_bps: last.map(|s| s.download_bps).unwrap_or(0),
            current_upload_bps: last.map(|s| s.upload_bps).unwrap_or(0),
            peak_download_bps,
            peak_upload_bps,
            peak_bps: peak_download_bps.max(peak_upload_bps),
        }
    }
}

fn global_speed_buffer() -> &'static Mutex<SpeedRingBuffer> {
    static BUFFER: OnceLock<Mutex<SpeedRingBuffer>> = OnceLock::new();
    BUFFER.get_or_init(|| Mutex::new(SpeedRingBuffer::new(DEFAULT_SPEED_CAPACITY)))
}

pub fn push_speed_json(download_bps: u64, upload_bps: u64) -> String {
    let mut guard = global_speed_buffer()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    let snap = guard.push(download_bps, upload_bps);
    serde_json::to_string(&snap).unwrap_or_else(|_| "{}".to_string())
}

pub fn reset_speed_buffer() {
    let mut guard = global_speed_buffer()
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    guard.reset();
}

#[derive(Debug, Clone, Deserialize)]
pub struct ConnectionByteEntry {
    #[serde(default)]
    pub upload: u64,
    #[serde(default)]
    pub download: u64,
    #[serde(default)]
    pub chains: Vec<String>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct TrafficShare {
    pub proxy_bytes: u64,
    pub direct_bytes: u64,
    pub reject_bytes: u64,
    pub total_bytes: u64,
    pub proxy_ratio: f64,
    pub direct_ratio: f64,
    pub reject_ratio: f64,
    pub has_data: bool,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum RouteBucket {
    Proxy,
    Direct,
    Reject,
}

fn classify_chains(chains: &[String]) -> RouteBucket {
    for raw in chains {
        let lower = raw.trim().to_ascii_lowercase();
        if lower == "reject"
            || lower == "rejectdrop"
            || lower == "reject-drop"
            || lower.contains("reject")
            || lower == "block"
        {
            return RouteBucket::Reject;
        }
    }
    if let Some(first) = chains.first() {
        let lower = first.trim().to_ascii_lowercase();
        if lower == "direct" || lower == "pass" {
            return RouteBucket::Direct;
        }
    }
    if let Some(last) = chains.last() {
        let lower = last.trim().to_ascii_lowercase();
        if lower == "direct" || lower == "pass" {
            return RouteBucket::Direct;
        }
    }
    RouteBucket::Proxy
}

pub fn compute_traffic_share(connections: &[ConnectionByteEntry]) -> TrafficShare {
    let mut proxy_bytes = 0u64;
    let mut direct_bytes = 0u64;
    let mut reject_bytes = 0u64;

    for conn in connections {
        let bytes = conn.upload.saturating_add(conn.download);
        if bytes == 0 {
            continue;
        }
        match classify_chains(&conn.chains) {
            RouteBucket::Proxy => proxy_bytes = proxy_bytes.saturating_add(bytes),
            RouteBucket::Direct => direct_bytes = direct_bytes.saturating_add(bytes),
            RouteBucket::Reject => reject_bytes = reject_bytes.saturating_add(bytes),
        }
    }

    let total_bytes = proxy_bytes
        .saturating_add(direct_bytes)
        .saturating_add(reject_bytes);

    if total_bytes == 0 {
        return TrafficShare {
            proxy_bytes: 0,
            direct_bytes: 0,
            reject_bytes: 0,
            total_bytes: 0,
            proxy_ratio: 0.0,
            direct_ratio: 0.0,
            reject_ratio: 0.0,
            has_data: false,
        };
    }

    let total_f = total_bytes as f64;
    TrafficShare {
        proxy_bytes,
        direct_bytes,
        reject_bytes,
        total_bytes,
        proxy_ratio: proxy_bytes as f64 / total_f,
        direct_ratio: direct_bytes as f64 / total_f,
        reject_ratio: reject_bytes as f64 / total_f,
        has_data: true,
    }
}

pub fn filter_valid_latency_ms(raw_ms: Option<i32>, is_running: bool) -> Option<i32> {
    if !is_running {
        return None;
    }
    raw_ms.filter(|&ms| (1..=MAX_VALID_LATENCY_MS).contains(&ms))
}

pub fn format_uptime_hms(started_at_ms: Option<i64>, now_ms: i64, is_running: bool) -> Option<String> {
    if !is_running {
        return None;
    }
    let started = started_at_ms?;
    let elapsed_sec = ((now_ms - started) / 1_000).max(0);
    let hours = elapsed_sec / 3_600;
    let minutes = (elapsed_sec % 3_600) / 60;
    let seconds = elapsed_sec % 60;
    Some(format!("{hours:02}:{minutes:02}:{seconds:02}"))
}

#[derive(Debug, Clone, Deserialize)]
pub struct PolicyGroupInput {
    pub name: String,
    #[serde(default)]
    pub group_type: String,
    #[serde(default)]
    pub selected: String,
    pub delay_ms: Option<i32>,
    #[serde(default)]
    pub node_count: usize,
    #[serde(default)]
    pub hidden: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PolicyGroupShortcut {
    pub name: String,
    pub group_type: String,
    pub selected: String,
    pub delay_ms: Option<i32>,
    pub node_count: usize,
}

#[derive(Debug, Clone, Deserialize)]
pub struct DashboardAggregateRequest {
    #[serde(default)]
    pub is_running: bool,
    pub started_at_ms: Option<i64>,
    #[serde(default)]
    pub now_ms: i64,
    pub primary_delay_ms: Option<i32>,
    #[serde(default)]
    pub download_bps: u64,
    #[serde(default)]
    pub upload_bps: u64,
    #[serde(default)]
    pub connections: Vec<ConnectionByteEntry>,
    #[serde(default)]
    pub groups: Vec<PolicyGroupInput>,
    #[serde(default = "default_max_shortcuts")]
    pub max_shortcuts: usize,
}

fn default_max_shortcuts() -> usize {
    6
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DashboardAggregateResponse {
    pub uptime_hms: Option<String>,
    pub latency_ms: Option<i32>,
    pub speed: SpeedBufferSnapshot,
    pub traffic_share: TrafficShare,
    pub shortcuts: Vec<PolicyGroupShortcut>,
}

pub fn aggregate_dashboard(request: &DashboardAggregateRequest) -> DashboardAggregateResponse {
    let speed = {
        let mut guard = global_speed_buffer()
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        if !request.is_running {
            guard.reset();
            guard.snapshot()
        } else {
            guard.push(request.download_bps, request.upload_bps)
        }
    };

    let traffic_share = if request.is_running {
        compute_traffic_share(&request.connections)
    } else {
        TrafficShare {
            proxy_bytes: 0,
            direct_bytes: 0,
            reject_bytes: 0,
            total_bytes: 0,
            proxy_ratio: 0.0,
            direct_ratio: 0.0,
            reject_ratio: 0.0,
            has_data: false,
        }
    };

    let max_items = request.max_shortcuts.clamp(1, 12);
    let shortcuts = request
        .groups
        .iter()
        .filter(|g| !g.hidden && !g.name.trim().is_empty())
        .take(max_items)
        .map(|g| PolicyGroupShortcut {
            name: g.name.clone(),
            group_type: g.group_type.clone(),
            selected: g.selected.clone(),
            delay_ms: filter_valid_latency_ms(g.delay_ms, request.is_running),
            node_count: g.node_count,
        })
        .collect();

    DashboardAggregateResponse {
        uptime_hms: format_uptime_hms(request.started_at_ms, request.now_ms, request.is_running),
        latency_ms: filter_valid_latency_ms(request.primary_delay_ms, request.is_running),
        speed,
        traffic_share,
        shortcuts,
    }
}

pub fn aggregate_dashboard_json(request_json: &str) -> Result<String, String> {
    let req: DashboardAggregateRequest = serde_json::from_str(request_json)
        .map_err(|err| format!("decode dashboard request: {err}"))?;
    let resp = aggregate_dashboard(&req);
    serde_json::to_string(&resp).map_err(|err| format!("encode dashboard response: {err}"))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn speed_ring_buffer_rolls_over_and_tracks_peak() {
        let mut buf = SpeedRingBuffer::new(3);
        let s1 = buf.push(100, 10);
        assert_eq!(s1.samples.len(), 1);
        assert_eq!(s1.peak_bps, 100);

        let _ = buf.push(500, 200);
        let _ = buf.push(250, 80);
        let s4 = buf.push(120, 40);

        assert_eq!(s4.samples.len(), 3);
        assert_eq!(s4.samples[0].download_bps, 500);
        assert_eq!(s4.current_download_bps, 120);
        assert_eq!(s4.current_upload_bps, 40);
        assert_eq!(s4.peak_download_bps, 500);
        assert_eq!(s4.peak_upload_bps, 200);
    }

    #[test]
    fn traffic_share_empty_returns_no_data() {
        let share = compute_traffic_share(&[]);
        assert!(!share.has_data);
        assert_eq!(share.total_bytes, 0);
        assert_eq!(share.proxy_ratio, 0.0);
    }

    #[test]
    fn traffic_share_classifies_proxy_direct_reject() {
        let entries = vec![
            ConnectionByteEntry {
                upload: 20,
                download: 80,
                chains: vec!["HK-01".to_string(), "Proxy".to_string()],
            },
            ConnectionByteEntry {
                upload: 10,
                download: 40,
                chains: vec!["DIRECT".to_string()],
            },
            ConnectionByteEntry {
                upload: 25,
                download: 25,
                chains: vec!["REJECT".to_string()],
            },
        ];
        let share = compute_traffic_share(&entries);
        assert!(share.has_data);
        assert_eq!(share.proxy_bytes, 100);
        assert_eq!(share.direct_bytes, 50);
        assert_eq!(share.reject_bytes, 50);
        assert_eq!(share.total_bytes, 200);
        assert!((share.proxy_ratio - 0.5).abs() < 1e-6);
        assert!((share.direct_ratio - 0.25).abs() < 1e-6);
        assert!((share.reject_ratio - 0.25).abs() < 1e-6);
    }

    #[test]
    fn latency_filter_drops_sentinel_and_disconnected() {
        assert_eq!(filter_valid_latency_ms(Some(42), true), Some(42));
        assert_eq!(filter_valid_latency_ms(Some(65535), true), None);
        assert_eq!(filter_valid_latency_ms(Some(0), true), None);
        assert_eq!(filter_valid_latency_ms(Some(42), false), None);
    }

    #[test]
    fn uptime_formats_hh_mm_ss() {
        assert_eq!(
            format_uptime_hms(Some(1_000), 3_726_000, true),
            Some("01:02:05".to_string())
        );
        assert_eq!(format_uptime_hms(Some(1_000), 3_726_000, false), None);
        assert_eq!(format_uptime_hms(None, 3_726_000, true), None);
    }
}
