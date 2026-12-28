use std::collections::HashMap;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use axum::http::HeaderMap;

const MAX_TRACKED_BUCKETS: usize = 10_000;

#[derive(Clone, Default)]
pub struct RequestRateLimiter {
    buckets: Arc<Mutex<Buckets>>,
}

#[derive(Default)]
struct Buckets {
    entries: HashMap<String, Window>,
    oldest_start: Option<Instant>,
}

struct Window {
    started_at: Instant,
    count: u32,
}

impl RequestRateLimiter {
    pub fn check(&self, headers: &HeaderMap, bucket: &str, limit: u32, window: Duration) -> bool {
        self.check_key(bucket, &client_key(headers), limit, window)
    }

    pub fn check_key(&self, bucket: &str, subject: &str, limit: u32, window: Duration) -> bool {
        if limit == 0 {
            return false;
        }

        let now = Instant::now();
        let key = format!("{bucket}:{subject}");
        let Ok(mut buckets) = self.buckets.lock() else {
            return false;
        };
        let Buckets {
            entries,
            oldest_start,
        } = &mut *buckets;

        if entries.len() >= MAX_TRACKED_BUCKETS && !entries.contains_key(&key) {
            // After a full scan freed nothing, even the oldest entry must be
            // eligible before another scan can help. Windows can vary by caller.
            if oldest_start.is_some_and(|start| now.duration_since(start) < window) {
                return false;
            }
            let mut oldest = now;
            entries.retain(|_, entry| {
                oldest = oldest.min(entry.started_at);
                now.duration_since(entry.started_at) < window
            });
            if entries.len() >= MAX_TRACKED_BUCKETS {
                *oldest_start = Some(oldest);
                return false;
            }
            *oldest_start = None;
        }

        let entry = entries.entry(key).or_insert(Window {
            started_at: now,
            count: 0,
        });
        if now.duration_since(entry.started_at) >= window {
            entry.started_at = now;
            entry.count = 0;
            *oldest_start = None;
        }
        if entry.count >= limit {
            return false;
        }
        entry.count += 1;
        true
    }
}

fn client_key(headers: &HeaderMap) -> String {
    for header_name in ["x-forwarded-for", "x-real-ip"] {
        if let Some(value) = headers
            .get(header_name)
            .and_then(|value| value.to_str().ok())
        {
            if let Some(client) = value
                .rsplit(',')
                .map(str::trim)
                .find(|value| !value.is_empty())
            {
                return client.to_string();
            }
        }
    }
    "direct".to_string()
}

#[cfg(test)]
mod tests {
    use std::time::Duration;

    use axum::http::{HeaderMap, HeaderValue};

    use super::{RequestRateLimiter, MAX_TRACKED_BUCKETS};

    #[test]
    fn full_limiter_rechecks_expiry_for_shorter_windows() {
        let limiter = RequestRateLimiter::default();
        let minute = Duration::from_secs(60);
        for i in 0..MAX_TRACKED_BUCKETS {
            assert!(limiter.check_key("chat", &i.to_string(), 2, minute));
        }
        {
            let mut buckets = limiter.buckets.lock().unwrap();
            buckets.entries.get_mut("chat:0").unwrap().started_at -= Duration::from_secs(30);
        }

        assert!(!limiter.check_key("chat", "new", 2, minute));
        assert!(!limiter.check_key("chat", "new", 2, minute));
        assert!(limiter.check_key("chat", "1", 2, minute));
        assert!(!limiter.check_key("chat", "1", 2, minute));
        assert!(limiter.check_key("chat", "new", 2, Duration::from_secs(15)));
        let buckets = limiter.buckets.lock().unwrap();
        assert!(!buckets.entries.contains_key("chat:0"));
        assert_eq!(buckets.entries["chat:new"].count, 1);
        assert_eq!(buckets.entries["chat:1"].count, 2);
    }

    #[test]
    fn rejects_requests_after_bucket_limit() {
        let limiter = RequestRateLimiter::default();
        let headers = HeaderMap::new();

        assert!(limiter.check(&headers, "pairing", 2, Duration::from_secs(60)));
        assert!(limiter.check(&headers, "pairing", 2, Duration::from_secs(60)));
        assert!(!limiter.check(&headers, "pairing", 2, Duration::from_secs(60)));
    }

    #[test]
    fn uses_proxy_appended_client_ip_for_separate_buckets() {
        let limiter = RequestRateLimiter::default();
        let mut first = HeaderMap::new();
        first.insert(
            "x-forwarded-for",
            HeaderValue::from_static("spoofed, 203.0.113.10"),
        );
        let mut second = HeaderMap::new();
        second.insert(
            "x-forwarded-for",
            HeaderValue::from_static("spoofed, 203.0.113.11"),
        );

        assert!(limiter.check(&first, "google", 1, Duration::from_secs(60)));
        assert!(!limiter.check(&first, "google", 1, Duration::from_secs(60)));
        assert!(limiter.check(&second, "google", 1, Duration::from_secs(60)));
    }

    #[test]
    fn authenticated_subjects_have_separate_rate_limit_keys() {
        let limiter = RequestRateLimiter::default();
        assert!(limiter.check_key("chat", "user-a", 1, Duration::from_secs(60)));
        assert!(!limiter.check_key("chat", "user-a", 1, Duration::from_secs(60)));
        assert!(limiter.check_key("chat", "user-b", 1, Duration::from_secs(60)));
    }
}
