mod abi;

use serde_json::{json, Value};
use std::{
    sync::{
        mpsc::{self, Receiver, TryRecvError},
        Mutex,
    },
    time::Instant,
};
type Reply = Result<Value, String>;
struct Job {
    id: String,
    start: Instant,
    rx: Receiver<Reply>,
    worker: std::thread::JoinHandle<()>,
}
static JOB: Mutex<Option<Job>> = Mutex::new(None);
fn dispatch(op: &str, p: &Value) -> Reply {
    // Reject unsupported calls before loading WinRT or opening a Store context.
    if !matches!(
        op,
        "poll" | "product" | "buy" | "restore" | "reconcile" | "finish"
    ) {
        return Err("unknown operation".into());
    }
    let mut slot = JOB.lock().map_err(|_| "worker unavailable")?;
    if op == "poll" {
        let job = slot
            .as_ref()
            .filter(|j| p["request"] == j.id)
            .ok_or("unknown request")?;
        let result = match job.rx.try_recv() {
            Ok(v) => v.map(|v| json!({"done":true,"value":v})),
            Err(TryRecvError::Empty) if job.start.elapsed().as_secs() < 600 => {
                return Ok(json!({"done":false}))
            }
            Err(TryRecvError::Empty) => {
                *slot = None;
                return Err("worker interrupted or timed out".into());
            }
            Err(TryRecvError::Disconnected) => Err("worker interrupted or timed out".into()),
        };
        // Receiving a reply does not guarantee the thread has left this DLL.
        if let Some(job) = slot.take() {
            job.worker.join().map_err(|_| "worker interrupted")?;
        }
        return result;
    }
    if slot
        .as_ref()
        .is_some_and(|j| j.start.elapsed().as_secs() < 600)
    {
        return Err("busy".into());
    }
    static NEXT: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(1);
    let id = NEXT
        .fetch_add(1, std::sync::atomic::Ordering::Relaxed)
        .to_string();
    let (tx, rx) = mpsc::channel();
    let op = op.to_owned();
    let p = p.clone();
    let worker = std::thread::Builder::new()
        .spawn(move || {
            let _ = tx.send(perform(&op, &p).map_err(|e| e.to_string()));
        })
        .map_err(|_| "cannot spawn worker")?;
    *slot = Some(Job {
        id: id.clone(),
        rx,
        worker,
        start: Instant::now(),
    });
    Ok(json!({"request":id}))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn unsupported_requests_never_start_store_jobs() {
        for op in ["acceptanceUnknownOperation", "", "BUY", "purchase"] {
            assert_eq!(
                dispatch(op, &json!({"id":"example"})),
                Err("unknown operation".into())
            );
            assert!(JOB.lock().unwrap().is_none());
        }
        assert_eq!(
            dispatch("poll", &json!({"request":"0"})),
            Err("unknown request".into())
        );
    }
}
type Outcome<T = Value> = Result<T, Box<dyn std::error::Error>>;

use windows::{
    core::{Interface, HSTRING},
    Services::Store::*,
    Win32::{
        System::WinRT::*,
        UI::{Shell::IInitializeWithWindow, WindowsAndMessaging::*},
    },
};
use windows_collections::IIterable;
fn item(id: &str) -> Value {
    json!({"store":"microsoft","state":"purchased","products":[id],"quantity":1,"token":format!("microsoft:{id}")})
}
fn perform(op: &str, p: &Value) -> Outcome {
    unsafe {
        RoInitialize(RO_INIT_MULTITHREADED)?;
    }
    struct Guard;
    impl Drop for Guard {
        fn drop(&mut self) {
            unsafe { RoUninitialize() }
        }
    }
    let _guard = Guard;
    let context = StoreContext::GetDefault()?;
    let kinds = IIterable::<HSTRING>::from(vec![HSTRING::from("Durable")]);
    if matches!(op, "restore" | "reconcile" | "finish") {
        let result = context.GetUserCollectionAsync(&kinds)?.get()?;
        result.ExtendedError()?.ok()?;
        let products = result.Products()?;
        if op == "finish" {
            if p["consumable"] == true {
                return Err("consumables unsupported".into());
            }
            let id = p["token"]
                .as_str()
                .and_then(|s| s.strip_prefix("microsoft:"))
                .ok_or("invalid token")?;
            return Ok(json!(products.HasKey(&HSTRING::from(id))?));
        }
        let mut owned = vec![];
        for pair in products {
            owned.push(item(&pair.Key()?.to_string()))
        }
        return Ok(json!(owned));
    }
    let id = p["id"]
        .as_str()
        .filter(|s| !s.is_empty() && s.len() <= 255)
        .ok_or("invalid id")?;
    if !p["offerToken"].is_null() {
        return Err("unsupported offer".into());
    }
    let key = HSTRING::from(id);
    let ids = IIterable::<HSTRING>::from(vec![key.clone()]);
    let result = context.GetStoreProductsAsync(&kinds, &ids)?.get()?;
    result.ExtendedError()?.ok()?;
    let product = result.Products()?.Lookup(&key)?;
    if op == "product" {
        let price = product.Price()?;
        return Ok(
            json!({"id":id,"title":product.Title()?.to_string(),"description":product.Description()?.to_string(),"offers":[{"price":price.FormattedPrice()?.to_string(),"currency":price.CurrencyCode()?.to_string()}]}),
        );
    }
    if op != "buy" {
        return Err("unknown operation".into());
    }
    unsafe {
        let window = GetForegroundWindow();
        let mut pid = 0;
        GetWindowThreadProcessId(window, Some(&mut pid));
        if pid != std::process::id() {
            return Err("app must be foreground".into());
        }
        context
            .cast::<IInitializeWithWindow>()?
            .Initialize(window)?;
    }
    let purchase = context.RequestPurchaseAsync(&key)?.get()?;
    match purchase.Status()? {
        StorePurchaseStatus::Succeeded | StorePurchaseStatus::AlreadyPurchased => Ok(item(id)),
        StorePurchaseStatus::NotPurchased => Err("cancelled".into()),
        _ => Err("purchase_failed".into()),
    }
}
