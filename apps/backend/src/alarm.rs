use chrono::{DateTime, Utc};
use tokio_postgres::{GenericClient, Row};

use crate::error::{AppError, AppResult};
use crate::models::AlarmKind;

pub(crate) struct AlarmWrite {
    pub id: String,
    pub device_id: String,
    pub kind: AlarmKind,
    pub series_id: String,
    pub generation: i64,
    pub severity: String,
    pub title: String,
    pub message: String,
    pub fire_at: DateTime<Utc>,
    pub hidden_buffer_applied: bool,
    pub requires_acknowledgement: bool,
    pub expires_at: Option<DateTime<Utc>>,
}

pub(crate) async fn persist_alarm<C>(client: &C, alarm: &AlarmWrite) -> AppResult<Row>
where
    C: GenericClient + Sync,
{
    let row = client
        .query_opt(
            "INSERT INTO alarms (
                 id, device_id, kind, series_id, generation, severity, title, message,
                 fire_at, hidden_buffer_applied, requires_acknowledgement, expires_at, status
             ) VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11, $12, 'pending')
             ON CONFLICT (id) DO UPDATE SET
                 kind = EXCLUDED.kind,
                 severity = EXCLUDED.severity, title = EXCLUDED.title,
                 message = EXCLUDED.message, fire_at = EXCLUDED.fire_at,
                 hidden_buffer_applied = EXCLUDED.hidden_buffer_applied,
                 requires_acknowledgement = EXCLUDED.requires_acknowledgement,
                 expires_at = EXCLUDED.expires_at, status = 'pending', delivery_attempts = 0,
                 last_delivered_at = NULL, delivery_token = NULL,
                 delivery_lease_expires_at = NULL, scheduled_local_id = NULL,
                 scheduled_at = NULL, cancellation_confirmed_at = NULL, updated_at = now()
             WHERE alarms.device_id = EXCLUDED.device_id
               AND alarms.series_id = EXCLUDED.series_id
               AND alarms.generation = EXCLUDED.generation
               AND NOT EXISTS (
                   SELECT 1 FROM alarm_action_replays
                   WHERE original_alarm_id = alarms.id AND action = 'snooze'
               )
             RETURNING id, kind, series_id, generation, delivery_token, severity, title,
                 message, fire_at, hidden_buffer_applied, requires_acknowledgement, expires_at",
            &[
                &alarm.id,
                &alarm.device_id,
                &alarm.kind.as_str(),
                &alarm.series_id,
                &alarm.generation,
                &alarm.severity,
                &alarm.title,
                &alarm.message,
                &alarm.fire_at,
                &alarm.hidden_buffer_applied,
                &alarm.requires_acknowledgement,
                &alarm.expires_at,
            ],
        )
        .await?
        .ok_or_else(|| AppError::Conflict("alarm ID conflicts with an existing alarm".into()))?;
    let outbox_id = format!("wake:{}:{}", alarm.series_id, alarm.device_id);
    client
        .execute(
            "INSERT INTO alarm_wake_outbox (id, device_id, alarm_id)
             VALUES ($1, $2, $3)
             ON CONFLICT (id) DO UPDATE SET alarm_id = EXCLUDED.alarm_id,
                 status = 'pending', lease_token = NULL, lease_expires_at = NULL,
                 attempts = 0, next_attempt_at = now(), last_error = NULL,
                 updated_at = now()",
            &[&outbox_id, &alarm.device_id, &alarm.id],
        )
        .await?;
    Ok(row)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn test_alarm(device_id: &str) -> AlarmWrite {
        AlarmWrite {
            id: format!("{device_id}-alarm-old"),
            device_id: device_id.to_string(),
            kind: AlarmKind::Test,
            series_id: format!("{device_id}-series"),
            generation: 1,
            severity: "normal".into(),
            title: "test".into(),
            message: "test".into(),
            fire_at: Utc::now(),
            hidden_buffer_applied: false,
            requires_acknowledgement: false,
            expires_at: None,
        }
    }

    #[tokio::test]
    #[ignore = "requires ANTIROT_MIGRATION_TEST_DATABASE_URL pointing to disposable PostgreSQL"]
    async fn alarm_upsert_preserves_device_and_snooze_identity() -> anyhow::Result<()> {
        let database_url = std::env::var("ANTIROT_MIGRATION_TEST_DATABASE_URL")?;
        let pool = crate::db::create_pool(&database_url).await?;
        crate::db::migrate(&pool).await?;
        let mut client = pool.get().await?;
        let transaction = client.transaction().await?;
        let device = uuid::Uuid::new_v4().to_string();
        let other = uuid::Uuid::new_v4().to_string();
        for id in [&device, &other] {
            transaction.execute(
                "INSERT INTO devices (device_id, platform, app_version, notification_capability, usage_capability)
                 VALUES ($1, 'ios', 'test', 'remote_notification', 'none')",
                &[id],
            ).await?;
        }

        let mut alarm = test_alarm(&device);
        persist_alarm(&*transaction, &alarm).await?;
        alarm.title = "updated".into();
        persist_alarm(&*transaction, &alarm).await?;
        transaction
            .execute(
                "UPDATE alarm_wake_outbox SET status='completed' WHERE alarm_id=$1",
                &[&alarm.id],
            )
            .await?;
        alarm.device_id = other;
        assert!(matches!(
            persist_alarm(&*transaction, &alarm).await,
            Err(AppError::Conflict(_))
        ));
        alarm.device_id = device.clone();

        let mut replacement = test_alarm(&device);
        replacement.id = format!("{device}-replacement");
        replacement.series_id = format!("{device}-snooze");
        replacement.generation = 2;
        persist_alarm(&*transaction, &replacement).await?;
        transaction
            .execute(
                "UPDATE alarms SET status='cancelled' WHERE id=$1",
                &[&alarm.id],
            )
            .await?;
        transaction
            .execute(
                "INSERT INTO alarm_action_replays
                 (original_alarm_id, action, parameters_hash, duration_minutes, request_device_id,
                  replacement_alarm_id, replacement_series_id, replacement_generation)
                 VALUES ($1, 'snooze', 'minutes:9', 9, $2, $3, $4, 2)",
                &[&alarm.id, &device, &replacement.id, &replacement.series_id],
            )
            .await?;
        assert!(matches!(
            persist_alarm(&*transaction, &alarm).await,
            Err(AppError::Conflict(_))
        ));
        let row = transaction
            .query_one(
                "SELECT device_id, status, title FROM alarms WHERE id=$1",
                &[&alarm.id],
            )
            .await?;
        assert_eq!(row.get::<_, String>("device_id"), device);
        assert_eq!(row.get::<_, String>("status"), "cancelled");
        assert_eq!(row.get::<_, String>("title"), "updated");
        let wake = transaction
            .query_one(
                "SELECT status FROM alarm_wake_outbox WHERE alarm_id=$1",
                &[&alarm.id],
            )
            .await?;
        assert_eq!(wake.get::<_, String>("status"), "completed");
        transaction.rollback().await?;
        Ok(())
    }

    #[tokio::test]
    #[ignore = "requires ANTIROT_MIGRATION_TEST_DATABASE_URL pointing to disposable PostgreSQL"]
    async fn replacement_alarm_wake_gets_a_fresh_retry_window() -> anyhow::Result<()> {
        let database_url = std::env::var("ANTIROT_MIGRATION_TEST_DATABASE_URL")?;
        let pool = crate::db::create_pool(&database_url).await?;
        crate::db::migrate(&pool).await?;
        let mut client = pool.get().await?;
        let transaction = client.transaction().await?;
        let device_id = uuid::Uuid::new_v4().to_string();
        transaction.execute(
            "INSERT INTO devices (device_id, platform, app_version, notification_capability, usage_capability)
             VALUES ($1, 'ios', 'test', 'remote_notification', 'none')",
            &[&device_id],
        ).await?;

        let mut alarm = test_alarm(&device_id);
        persist_alarm(&*transaction, &alarm).await?;
        transaction
            .execute(
                "UPDATE alarm_wake_outbox SET status='failed', attempts=10,
                 next_attempt_at=now()+interval '1 hour', last_error='previous wake failed'
             WHERE device_id=$1",
                &[&device_id],
            )
            .await?;

        alarm.id = format!("{device_id}-alarm-new");
        alarm.generation += 1;
        persist_alarm(&*transaction, &alarm).await?;
        let wake = transaction
            .query_one(
                "SELECT alarm_id, status, attempts, next_attempt_at <= now() AS ready, last_error
             FROM alarm_wake_outbox WHERE device_id=$1",
                &[&device_id],
            )
            .await?;
        assert_eq!(wake.get::<_, String>("alarm_id"), alarm.id);
        assert_eq!(wake.get::<_, String>("status"), "pending");
        assert_eq!(wake.get::<_, i32>("attempts"), 0);
        assert!(wake.get::<_, bool>("ready"));
        assert_eq!(wake.get::<_, Option<String>>("last_error"), None);

        transaction.rollback().await?;
        Ok(())
    }
}
