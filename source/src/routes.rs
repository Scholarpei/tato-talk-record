use super::{jni_return, start_handshake, PotatoConnection};
use jni::{
    objects::JObject,
    sys::{jboolean, jstring},
    JNIEnv,
};
use std::sync::{
    atomic::{AtomicUsize, Ordering},
    mpsc, Mutex,
};
use std::time::{Duration, Instant};
use tatotalk_cli::transport::ENDPOINT_CANDIDATES;

const TIMEOUT: Duration = Duration::from_secs(3);
// First two are the previous Android address and the general DC from help.getConfig.
fn addresses() -> impl Iterator<Item = &'static str> {
    ["15.197.203.98:20335", "35.71.173.167:20334"]
        .into_iter()
        .chain(ENDPOINT_CANDIDATES.iter().copied())
}

const UNKNOWN: usize = usize::MAX;
static ACTIVE: AtomicUsize = AtomicUsize::new(UNKNOWN);
static DISCOVERY: Mutex<Option<Instant>> = Mutex::new(None);

pub(super) fn matches(endpoint: &str, conn: &PotatoConnection) -> bool {
    let address = if endpoint == "auto" {
        addresses()
            .nth(ACTIVE.load(Ordering::Acquire))
            .unwrap_or("")
    } else {
        endpoint
    };
    address
        .split_once(':')
        .is_some_and(|(host, port)| host == conn.host && port.parse() == Ok(conn.port))
}

// Probe only the first protocol round trip. No account, key or video data is sent.
fn probe() -> mpsc::Receiver<(usize, Option<u64>)> {
    let (sender, receiver) = mpsc::channel();
    for (index, address) in addresses().enumerate() {
        let tx = sender.clone();
        let _ = std::thread::Builder::new().spawn(move || {
            let start = Instant::now();
            let ms = start_handshake(address, TIMEOUT)
                .ok()
                .map(|_| start.elapsed().as_millis() as u64);
            let _ = tx.send((index, ms));
        });
    }
    receiver
}

pub(super) fn open<T>(
    endpoint: &str,
    dial: impl Fn(&str, Duration) -> Result<T, String>,
) -> Result<T, String> {
    if endpoint != "auto" {
        return dial(endpoint, super::DEFAULT_TIMEOUT);
    }
    // Only discovery is serialized. Established routes serve concurrent lanes.
    loop {
        let index = ACTIVE.load(Ordering::Acquire);
        if let Some(address) = addresses().nth(index) {
            if let Ok(connection) = dial(address, TIMEOUT) {
                return Ok(connection);
            }
        }
        let mut offline = DISCOVERY.lock().unwrap_or_else(|e| e.into_inner());
        if ACTIVE.load(Ordering::Acquire) != index {
            continue;
        }
        if offline.is_some_and(|at| at.elapsed() < Duration::from_secs(2)) {
            return Err("NETWORK_OR_PROTOCOL".into());
        }
        // Try responders in arrival order. Only publish a complete handshake.
        for (candidate, latency) in probe() {
            if latency.is_none() {
                continue;
            }
            let address = addresses().nth(candidate).unwrap();
            if let Ok(connection) = dial(address, TIMEOUT) {
                ACTIVE.store(candidate, Ordering::Release);
                *offline = None;
                return Ok(connection);
            }
        }
        ACTIVE.store(UNKNOWN, Ordering::Release);
        *offline = Some(Instant::now());
        return Err("NETWORK_OR_PROTOCOL".into());
    }
}

fn fastest(times: &[Option<u64>]) -> Option<usize> {
    times
        .iter()
        .enumerate()
        .filter_map(|(i, ms)| ms.map(|value| (value, i)))
        .min()
        .map(|(_, i)| i)
}

#[no_mangle]
pub extern "system" fn Java_tato_NativeTatoSource_preferRoute(
    mut env: JNIEnv<'_>,
    _this: JObject<'_>,
    address: jstring,
) {
    let Ok(address) = super::jni_string(&mut env, address) else { return };
    if let Some(index) = addresses().position(|candidate| candidate == address) {
        let mut offline = DISCOVERY.lock().unwrap_or_else(|e| e.into_inner());
        ACTIVE.store(index, Ordering::Release);
        *offline = None;
    }
}

#[no_mangle]
pub extern "system" fn Java_tato_NativeTatoSource_routeInfo(
    mut env: JNIEnv<'_>,
    _this: JObject<'_>,
    measure: jboolean,
    auto: jboolean,
) -> jstring {
    let mut times = vec![None; addresses().count()];
    if measure != 0 {
        for (index, ms) in probe() {
            times[index] = ms;
        }
        if auto != 0 {
            let mut offline = DISCOVERY.lock().unwrap_or_else(|e| e.into_inner());
            ACTIVE.store(fastest(&times).unwrap_or(UNKNOWN), Ordering::Release);
            *offline = None;
        }
    }
    let result = serde_json::json!({
        "addresses": addresses().collect::<Vec<_>>(), "times": times,
        "active": addresses().nth(ACTIVE.load(Ordering::Acquire))
    });
    jni_return(&mut env, result.to_string())
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn ranking_skips_failed_routes() {
        assert_eq!(fastest(&[None, Some(320), Some(120)]), Some(2));
        assert_eq!(fastest(&[None, None]), None);
        assert_eq!(addresses().nth(UNKNOWN), None);
    }
    #[test]
    fn manual_route_stays_pinned() {
        let endpoint = addresses().next().unwrap();
        assert_eq!(
            open(endpoint, |address, _| Ok(address.to_owned())).unwrap(),
            endpoint
        );
    }
}
