//! Explicit "test this speech endpoint" check (S4, server plan §7).
//!
//! Sends a bundled, generated, silent one-second WAV: no personal audio, no
//! recording, no text prompt. A success means the endpoint accepted audio and
//! answered in the transcription shape. It does not prove transcription quality
//! and never proves the model list. Callers must run this only after an explicit
//! user action for the displayed destination (brief K24).

use std::time::Duration;

use hyper::body::Bytes;

use super::transcribe::{transcribe, Failure, TranscribeRequest};
use crate::settings::Endpoint;

/// One second of 16 kHz mono PCM16 silence, sent as a WAV. Generated in code
/// so no audio file is bundled or versioned.
pub fn bundled_test_pcm() -> Bytes {
    Bytes::from(vec![0u8; 16_000 * 2])
}

/// Outcome of an explicit endpoint check. Content-free by construction.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum SpeechCheck {
    /// The endpoint accepted the bundled audio and returned a transcript shape.
    Accepted,
    /// The check failed; the failure says why without exposing content.
    Failed(Failure),
}

/// Run the explicit speech check for one endpoint.
pub async fn check_speech(endpoint: &Endpoint, api_key: &str, timeout: Duration) -> SpeechCheck {
    let request = TranscribeRequest {
        endpoint,
        api_key,
        pcm: bundled_test_pcm(),
        language: Some("en"),
    };
    match transcribe(request, timeout).await {
        Ok(_) => SpeechCheck::Accepted,
        Err(failure) => SpeechCheck::Failed(failure),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn bundled_wav_is_a_valid_one_second_16k_mono_pcm16_file() {
        let pcm = bundled_test_pcm();
        let header = super::super::transcribe::wav_header(pcm.len());
        let wav = [&header[..], &pcm[..]].concat();
        assert_eq!(&wav[0..4], b"RIFF");
        assert_eq!(&wav[8..12], b"WAVE");
        assert_eq!(wav.len(), 44 + 32_000);
        // Structural check: sample rate, channels and width as the server expects.
        assert_eq!(u32::from_le_bytes(wav[24..28].try_into().unwrap()), 16_000);
        assert_eq!(u16::from_le_bytes(wav[22..24].try_into().unwrap()), 1);
        assert_eq!(u16::from_le_bytes(wav[34..36].try_into().unwrap()), 16);
        assert!(wav[44..].iter().all(|b| *b == 0), "silence only, no personal audio");
    }

    /// Live check against a running karga-whisper (or any OpenAI-compatible server).
    /// Ignored by default: set KARGA_WHISPER_URL (e.g. http://127.0.0.1:8905/v1) and
    /// KARGA_WHISPER_TOKEN, then run `cargo test --lib live_speech_check -- --ignored`.
    #[tokio::test]
    #[ignore = "needs a running speech server; set KARGA_WHISPER_URL and KARGA_WHISPER_TOKEN"]
    async fn live_speech_check() {
        let url = std::env::var("KARGA_WHISPER_URL").expect("KARGA_WHISPER_URL");
        let token = std::env::var("KARGA_WHISPER_TOKEN").expect("KARGA_WHISPER_TOKEN");
        let endpoint = Endpoint { url, model: "karga-whisper".into() };
        let outcome = check_speech(&endpoint, &token, Duration::from_secs(30)).await;
        assert_eq!(outcome, SpeechCheck::Accepted);
    }
}
