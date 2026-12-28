use std::env;
use std::time::Duration as StdDuration;

use anyhow::{Context, Result};
use chrono::{DateTime, Duration, Utc};
use deadpool_postgres::Pool;
use uuid::Uuid;

use crate::auth::token_hash;
use crate::config::Config;
use crate::db;

pub async fn run_pair_command(config: Config, args: &[String]) -> Result<()> {
    let workspace_id = option_value(args, "--workspace")?
        .or_else(|| env::var("ANTIROT_WORKSPACE_ID").ok())
        .unwrap_or_else(|| "default".to_string());
    let timeout_secs = option_value(args, "--timeout")?
        .map(|value| value.parse::<u64>())
        .transpose()
        .context("--timeout requires a number of seconds")?
        .unwrap_or(60)
        .clamp(15, 300);
    let pool = db::create_pool(&config.database_url).await?;
    db::migrate(&pool).await?;
    let session = create_pairing_session(&pool, &workspace_id, timeout_secs).await?;

    println!("Use a compatible device client that supports /v1/pairing/claim.");
    println!("Enter code: {}", session.code);
    println!("Expires at {}.", session.expires_at);
    println!();
    println!("Waiting for device...");

    match wait_for_claim(&pool, &session.id, session.expires_at).await? {
        Some(claim) => {
            println!(
                "Paired: {} ({})",
                claim.device_name.unwrap_or_else(|| "Phone".to_string()),
                claim.device_id
            );
        }
        None => {
            println!("Pairing expired. Run the command again.");
        }
    }

    Ok(())
}

struct PairingSession {
    id: String,
    code: String,
    expires_at: DateTime<Utc>,
}

async fn create_pairing_session(
    pool: &Pool,
    workspace_id: &str,
    timeout_secs: u64,
) -> Result<PairingSession> {
    let code = Uuid::new_v4().simple().to_string();
    let code_hash = token_hash(&code);
    let id = Uuid::new_v4().to_string();
    let expires_at = Utc::now() + Duration::seconds(timeout_secs as i64);
    let client = pool.get().await?;
    client
        .execute(
            "
            INSERT INTO pairing_sessions (id, workspace_id, code_hash, expires_at)
            VALUES ($1, $2, $3, $4)
            ",
            &[&id, &workspace_id, &code_hash, &expires_at],
        )
        .await
        .context("failed to create pairing session")?;
    Ok(PairingSession {
        id,
        code,
        expires_at,
    })
}

struct PairingClaim {
    device_id: String,
    device_name: Option<String>,
}

async fn wait_for_claim(
    pool: &Pool,
    session_id: &str,
    deadline: DateTime<Utc>,
) -> Result<Option<PairingClaim>> {
    loop {
        let final_poll = Utc::now() >= deadline;
        let client = pool.get().await?;
        if let Some(row) = client
            .query_opt(
                "
                SELECT claimed_device_id, device_name
                FROM pairing_sessions
                WHERE id = $1
                  AND used_at IS NOT NULL
                ",
                &[&session_id],
            )
            .await?
        {
            let device_id: Option<String> = row.get("claimed_device_id");
            if let Some(device_id) = device_id {
                return Ok(Some(PairingClaim {
                    device_id,
                    device_name: row.get("device_name"),
                }));
            }
        }
        drop(client);
        if final_poll {
            return Ok(None);
        }
        let remaining = (deadline - Utc::now()).to_std().unwrap_or_default();
        tokio::time::sleep(remaining.min(StdDuration::from_secs(1))).await;
    }
}

fn option_value(args: &[String], name: &str) -> Result<Option<String>> {
    let Some(index) = args.iter().position(|arg| arg == name) else {
        return Ok(None);
    };
    let value = args
        .get(index + 1)
        .filter(|value| !value.trim().is_empty() && !value.trim_start().starts_with("--"))
        .with_context(|| format!("{name} requires a value"))?;
    Ok(Some(value.clone()))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn missing_pair_options_do_not_consume_flags_or_use_defaults() {
        let args = ["--workspace".into(), "--timeout".into(), "30".into()];
        assert!(option_value(&args, "--workspace").is_err());
        assert!(option_value(&args[..1], "--workspace").is_err());
        assert_eq!(
            option_value(&args, "--timeout").unwrap().as_deref(),
            Some("30")
        );
        assert_eq!(option_value(&[], "--workspace").unwrap(), None);
    }
}
