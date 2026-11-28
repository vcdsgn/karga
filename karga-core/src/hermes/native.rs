//! Purpose/profile-bound HTTP and WebSocket dials. No legacy token fallback or redirects.
use super::{control::origin, Error, Gateway, HttpRoute, Profile, Refusal, Result};
use http_body_util::{BodyExt, Empty};
use hyper::{body::Bytes, Request};
use hyper_util::rt::TokioIo;
use serde_json::Value;
use std::{
    path::{Path, PathBuf},
    sync::Arc,
    time::Duration,
};
use tokio::{
    io::{AsyncRead, AsyncWrite},
    net::TcpStream,
    time::timeout,
};
use tokio_tungstenite::{
    connect_async_with_config,
    tungstenite::{client::IntoClientRequest, protocol::WebSocketConfig},
    MaybeTlsStream, WebSocketStream,
};
use zeroize::Zeroizing;

const DEADLINE: Duration = Duration::from_secs(5);
const BODY_LIMIT: usize = 1_048_576;
pub type NativeSocket = WebSocketStream<MaybeTlsStream<TcpStream>>;
#[derive(Clone, Debug)]
pub struct ProfileConnection {
    gateway: Gateway,
    profile_id: PathBuf,
    name: String,
}
impl Gateway {
    /// Existing Hermes discovery list, reduced to validated names/availability, never provider keys.
    pub async fn profiles(&self) -> Result<Vec<Profile>> {
        let connection = ProfileConnection {
            gateway: self.clone(),
            profile_id: self.home.clone(),
            name: "default".into(),
        };
        let data = connection.get_json("/api/profiles").await?;
        let rows = data["profiles"]
            .as_array()
            .filter(|r| r.len() <= 1024)
            .ok_or(Error::Protocol)?;
        let mut seen = std::collections::HashSet::new();
        let mut profiles = Vec::new();
        for row in rows {
            let name = row["name"]
                .as_str()
                .filter(|n| crate::settings::profile_name(n))
                .ok_or(Error::Protocol)?;
            if !seen.insert(name) {
                return Err(Error::Protocol);
            }
            let expected = if name == "default" {
                self.home.clone()
            } else {
                self.home.join("profiles").join(name)
            };
            if row["path"].as_str().map(Path::new) != Some(expected.as_path()) {
                return Err(Error::Identity);
            }
            profiles.push(Profile {
                name: name.into(),
                served: self
                    .descriptor
                    .served_profiles
                    .iter()
                    .any(|p| p.home == expected),
            });
        }
        if !seen.contains("default") {
            return Err(Error::Identity);
        }
        profiles
            .sort_by(|a, b| (a.name != "default", &a.name).cmp(&(b.name != "default", &b.name)));
        Ok(profiles)
    }
    pub fn select(&self, name: &str) -> Result<ProfileConnection> {
        if !crate::settings::profile_name(name) {
            return Err(Error::ProfileUnavailable);
        }
        let profile_id = if name == "default" {
            self.home.clone()
        } else {
            self.home.join("profiles").join(name)
        };
        if !self
            .descriptor
            .served_profiles
            .iter()
            .any(|p| p.profile_id == profile_id)
        {
            return Err(Error::ProfileUnavailable);
        }
        Ok(ProfileConnection {
            gateway: self.clone(),
            profile_id,
            name: name.into(),
        })
    }
}
impl ProfileConnection {
    pub fn name(&self) -> &str {
        &self.name
    }
    pub fn profile_id(&self) -> &Path {
        &self.profile_id
    }
    /// Read-only setup/history surfaces. Runtime REST allowlisting is a separate bridge boundary.
    pub async fn get_json(&self, path: &str) -> Result<Value> {
        let route = match path {
            "/api/profiles" => HttpRoute::Profiles,
            "/api/config" => HttpRoute::Config,
            "/api/sessions" => HttpRoute::Sessions,
            _ => return Err(Error::Protocol),
        };
        let ticket = self.gateway.ticket(&self.profile_id, "native-http").await?;
        let mut url = origin(&self.gateway.descriptor.api_origin)?;
        url.set_path(path);
        if path != "/api/profiles" {
            url.query_pairs_mut().append_pair("profile", &self.name);
        }
        let host = url
            .host_str()
            .ok_or(Error::Protocol)?
            .trim_matches(['[', ']'])
            .to_owned();
        let port = url.port().ok_or(Error::Protocol)?;
        timeout(DEADLINE, async {
            let tcp = TcpStream::connect((host.as_str(), port))
                .await
                .map_err(|_| Error::Transport)?;
            trait Io: AsyncRead + AsyncWrite + Unpin + Send {}
            impl<T: AsyncRead + AsyncWrite + Unpin + Send> Io for T {}
            let io: Box<dyn Io> = if url.scheme() == "https" {
                let roots = rustls::RootCertStore::from_iter(
                    webpki_roots::TLS_SERVER_ROOTS.iter().cloned(),
                );
                let config = rustls::ClientConfig::builder_with_provider(Arc::new(
                    rustls::crypto::ring::default_provider(),
                ))
                .with_safe_default_protocol_versions()
                .map_err(|_| Error::Transport)?
                .with_root_certificates(roots)
                .with_no_client_auth();
                let name = rustls::pki_types::ServerName::try_from(host.clone())
                    .map_err(|_| Error::Protocol)?;
                Box::new(
                    tokio_rustls::TlsConnector::from(Arc::new(config))
                        .connect(name, tcp)
                        .await
                        .map_err(|_| Error::Transport)?,
                )
            } else {
                Box::new(tcp)
            };
            let (mut sender, connection) = hyper::client::conn::http1::Builder::new()
                .max_buf_size(32768)
                .handshake(TokioIo::new(io))
                .await
                .map_err(|_| Error::Transport)?;
            struct Driver(tokio::task::JoinHandle<()>);
            impl Drop for Driver {
                fn drop(&mut self) {
                    self.0.abort();
                }
            }
            let _driver = Driver(tokio::spawn(async move {
                let _ = connection.await;
            }));
            let target = &url[url::Position::BeforePath..];
            let request = Request::builder()
                .method("GET")
                .uri(target)
                .header(
                    "Host",
                    &url[url::Position::BeforeHost..url::Position::AfterPort],
                )
                .header("X-Hermes-Gateway-Ticket", ticket.expose())
                .header("Accept", "application/json")
                .body(Empty::<Bytes>::new())
                .map_err(|_| Error::Protocol)?;
            let response = sender
                .send_request(request)
                .await
                .map_err(|_| Error::Transport)?;
            if !response.status().is_success() {
                return Err(Error::Refused(Refusal::Http {
                    route,
                    status: response.status().as_u16(),
                }));
            }
            if response.headers().get("content-encoding").is_some() {
                return Err(Error::Protocol);
            }
            let mut body = response.into_body();
            let mut data = Zeroizing::new(Vec::new());
            while let Some(frame) = body.frame().await {
                if let Ok(bytes) = frame.map_err(|_| Error::Transport)?.into_data() {
                    if data.len().saturating_add(bytes.len()) > BODY_LIMIT {
                        return Err(Error::TooLarge);
                    }
                    data.extend_from_slice(&bytes);
                }
            }
            serde_json::from_slice(&data).map_err(|_| Error::Protocol)
        })
        .await
        .map_err(|_| Error::Timeout)?
    }
    /// Official native ticket subprotocol. No credential-bearing query string, Origin or fallback.
    pub async fn connect_ws(&self) -> Result<NativeSocket> {
        let ticket = self.gateway.ticket(&self.profile_id, "interactive").await?;
        let mut url = origin(&self.gateway.descriptor.api_origin)?;
        let scheme = if url.scheme() == "https" { "wss" } else { "ws" };
        url.set_scheme(scheme).map_err(|_| Error::Protocol)?;
        url.set_path("/api/ws");
        let mut request = url
            .as_str()
            .into_client_request()
            .map_err(|_| Error::Protocol)?;
        request.headers_mut().insert(
            "Sec-WebSocket-Protocol",
            format!(
                "hermes-gateway-v1, hermes-gateway-ticket.{}",
                ticket.expose()
            )
            .parse()
            .map_err(|_| Error::Protocol)?,
        );
        let config = WebSocketConfig {
            max_message_size: Some(BODY_LIMIT),
            max_frame_size: Some(BODY_LIMIT),
            ..Default::default()
        };
        let (ws, response) = match timeout(
            DEADLINE,
            connect_async_with_config(request, Some(config), true),
        )
        .await
        {
            Err(_) => return Err(Error::Timeout),
            // The status Hermes answered the handshake with, when it answered at all.
            Ok(Err(error)) => {
                let status = match error {
                    tokio_tungstenite::tungstenite::Error::Http(refused) => {
                        refused.status().as_u16()
                    }
                    _ => 0,
                };
                return Err(Error::Refused(Refusal::Handshake { status }));
            }
            Ok(Ok(connected)) => connected,
        };
        if response
            .headers()
            .get("Sec-WebSocket-Protocol")
            .and_then(|h| h.to_str().ok())
            != Some("hermes-gateway-v1")
        {
            return Err(Error::Refused(Refusal::Subprotocol));
        }
        Ok(ws)
    }
}
