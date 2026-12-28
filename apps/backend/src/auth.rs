use axum::http::HeaderMap;
use chrono::{Duration, Utc};
use deadpool_postgres::Pool;
use jsonwebtoken::{decode, encode, DecodingKey, EncodingKey, Header, Validation};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use uuid::Uuid;

use crate::config::Config;
use crate::error::{AppError, AppResult};

pub const SESSION_COOKIE_NAME: &str = "antirot_session";
pub const SESSION_DAYS: i64 = 30;
const SESSION_ISSUER: &str = "https://api.antirot.org";
const SESSION_AUDIENCE: &str = "antirot-clients";

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SessionClaims {
    pub sub: String,
    pub device_id: String,
    pub ver: i64,
    pub jti: String,
    pub iat: usize,
    pub iss: String,
    pub aud: String,
    pub exp: usize,
}

pub fn require_admin_auth(headers: &HeaderMap, config: &Config) -> AppResult<()> {
    let token = bearer_token(headers).ok_or(AppError::Unauthorized)?;
    if constant_time_eq(token, &config.admin_token) {
        Ok(())
    } else {
        Err(AppError::Unauthorized)
    }
}

pub fn is_legacy_device_bootstrap(headers: &HeaderMap, config: &Config) -> bool {
    config.allow_legacy_device_bootstrap
        && bearer_token(headers).is_some_and(|token| constant_time_eq(token, &config.device_token))
}

pub async fn require_device_auth_for(
    headers: &HeaderMap,
    config: &Config,
    pool: &Pool,
    device_id: &str,
) -> AppResult<()> {
    if let Some(token) = bearer_token(headers) {
        if constant_time_eq(token, &config.admin_token) {
            return Ok(());
        }

        let client = pool.get().await?;
        let token_hash = token_hash(token);
        let matches = client
            .query_opt(
                "SELECT 1 FROM devices WHERE api_token_hash = $1 AND device_id = $2",
                &[&token_hash, &device_id],
            )
            .await?
            .is_some();
        if matches {
            return Ok(());
        }
    }

    if validated_session_from_headers(headers, config, pool)
        .await?
        .is_some_and(|claims| claims.device_id == device_id)
    {
        Ok(())
    } else {
        Err(AppError::Unauthorized)
    }
}

pub fn token_hash(token: &str) -> String {
    let mut hasher = Sha256::new();
    hasher.update(token.as_bytes());
    hex::encode(hasher.finalize())
}

pub fn bearer_token(headers: &HeaderMap) -> Option<&str> {
    let value = headers
        .get(axum::http::header::AUTHORIZATION)?
        .to_str()
        .ok()?;
    value.strip_prefix("Bearer ").map(str::trim)
}

pub(crate) fn constant_time_eq(left: &str, right: &str) -> bool {
    let left = left.as_bytes();
    let right = right.as_bytes();
    let max_len = left.len().max(right.len());
    let mut diff = left.len() ^ right.len();
    for index in 0..max_len {
        let a = *left.get(index).unwrap_or(&0);
        let b = *right.get(index).unwrap_or(&0);
        diff |= (a ^ b) as usize;
    }
    diff == 0
}

pub async fn get_user_id_from_auth(
    headers: &HeaderMap,
    config: &Config,
    pool: &Pool,
) -> AppResult<String> {
    if let Some(token) = bearer_token(headers) {
        if constant_time_eq(token, &config.admin_token) {
            return Ok("admin".to_string());
        }

        let client = pool.get().await?;
        let token_hash = token_hash(token);
        let row = client
            .query_opt(
                "SELECT user_id FROM devices WHERE api_token_hash = $1",
                &[&token_hash],
            )
            .await?;

        if let Some(row) = row {
            let user_id: Option<String> = row.get("user_id");
            if let Some(uid) = user_id {
                return Ok(uid);
            }
        }
    }

    if let Some(claims) = validated_session_from_headers(headers, config, pool).await? {
        return Ok(claims.sub);
    }

    Err(AppError::Unauthorized)
}

pub fn issue_session_jwt(
    config: &Config,
    user_id: &str,
    device_id: &str,
    session_version: i64,
) -> AppResult<String> {
    let issued_at = Utc::now();
    let expires_at = Utc::now() + Duration::days(SESSION_DAYS);
    let claims = SessionClaims {
        sub: user_id.to_string(),
        device_id: device_id.to_string(),
        ver: session_version,
        jti: Uuid::new_v4().to_string(),
        iat: issued_at.timestamp() as usize,
        iss: SESSION_ISSUER.to_string(),
        aud: SESSION_AUDIENCE.to_string(),
        exp: expires_at.timestamp() as usize,
    };
    encode(
        &Header::default(),
        &claims,
        &EncodingKey::from_secret(config.jwt_secret.as_bytes()),
    )
    .map_err(|_| AppError::Unauthorized)
}

pub fn session_cookie_header(token: &str, max_age_seconds: i64) -> String {
    format!(
        "{SESSION_COOKIE_NAME}={token}; Max-Age={max_age_seconds}; Path=/; HttpOnly; SameSite=Lax; Secure"
    )
}

pub fn expired_session_cookie_header() -> String {
    format!("{SESSION_COOKIE_NAME}=; Max-Age=0; Path=/; HttpOnly; SameSite=Lax; Secure")
}

pub fn session_from_headers(headers: &HeaderMap, config: &Config) -> Option<SessionClaims> {
    let token = session_cookie(headers)?;
    let mut validation = Validation::default();
    validation.set_issuer(&[SESSION_ISSUER]);
    validation.set_audience(&[SESSION_AUDIENCE]);
    decode::<SessionClaims>(
        token,
        &DecodingKey::from_secret(config.jwt_secret.as_bytes()),
        &validation,
    )
    .ok()
    .map(|data| data.claims)
}

pub async fn validated_session_from_headers(
    headers: &HeaderMap,
    config: &Config,
    pool: &Pool,
) -> AppResult<Option<SessionClaims>> {
    validate_session_claims(pool, session_from_headers(headers, config)).await
}

async fn validate_session_claims(
    pool: &Pool,
    claims: Option<SessionClaims>,
) -> AppResult<Option<SessionClaims>> {
    let Some(claims) = claims else {
        return Ok(None);
    };
    let client = pool.get().await?;
    let valid = client
        .query_opt(
            "SELECT 1 FROM devices
             WHERE device_id=$1 AND user_id=$2 AND session_version=$3",
            &[&claims.device_id, &claims.sub, &claims.ver],
        )
        .await?
        .is_some();
    Ok(valid.then_some(claims))
}

fn session_cookie(headers: &HeaderMap) -> Option<&str> {
    let value = headers.get(axum::http::header::COOKIE)?.to_str().ok()?;
    value.split(';').find_map(|part| {
        let trimmed = part.trim();
        let (name, token) = trimmed.split_once('=')?;
        (name == SESSION_COOKIE_NAME).then_some(token.trim())
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn session_lookup_distinguishes_missing_cookie_from_unavailable_pool() {
        let manager =
            deadpool_postgres::Manager::new(tokio_postgres::Config::new(), tokio_postgres::NoTls);
        let pool = Pool::builder(manager).build().unwrap();
        pool.close();
        assert!(validate_session_claims(&pool, None)
            .await
            .unwrap()
            .is_none());
        let claims = SessionClaims {
            sub: "synthetic".into(),
            device_id: "test-device".into(),
            ver: 1,
            jti: "test".into(),
            iat: 1,
            iss: SESSION_ISSUER.into(),
            aud: SESSION_AUDIENCE.into(),
            exp: 2,
        };
        assert!(matches!(
            validate_session_claims(&pool, Some(claims)).await,
            Err(AppError::Pool(_))
        ));
    }
}
