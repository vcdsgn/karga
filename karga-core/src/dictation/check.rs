//! Explicit "test this speech endpoint" check (S4, server plan §7).
//!
//! Sends a bundled, generated, silent one-second WAV: no personal audio, no
//! recording, no text prompt. A success means the endpoint accepted audio and
//! answered in the transcription shape. It does not prove transcription quality
//! and never proves the model list. Callers must run this only after an explicit
//! user action for the displayed destination (brief K24).

use std::time::Duration;

use super::transcribe::{transcribe, Failure, TranscribeRequest};
use crate::settings::Endpoint;

/// One second of 16 kHz mono PCM16 silence, wrapped in a WAV header. Generated
/// in code so no audio file is bundled or versioned.
pub fn bundled_test_wav() -> Vec<u8> {
    let data_len: u32 = 16_000 * 2;
    let mut v = Vec::with_capacity(44 + data_len as usize);
    v.extend_from_slice(b"RIFF");
    v.extend_from_slice(&(36 + data_len).to_le_bytes());
    v.extend_from_slice(b"WAVEfmt ");
    v.extend_from_slice(&16u32.to_le_bytes()); // PCM fmt chunk size
    v.extend_from_slice(&1u16.to_le_bytes()); // PCM
    v.extend_from_slice(&1u16.to_le_bytes()); // mono
    v.extend_from_slice(&16_000u32.to_le_bytes());
    v.extend_from_slice(&32_000u32.to_le_bytes()); // byte rate
    v.extend_from_slice(&2u16.to_le_bytes()); // block align
    v.extend_from_slice(&16u16.to_le_bytes()); // bits per sample
    v.extend_from_slice(b"data");
    v.extend_from_slice(&data_len.to_le_bytes());
    v.resize(44 + data_len as usize, 0);
    v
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
    let wav = bundled_test_wav();
    let request = TranscribeRequest {
        endpoint,
        api_key,
        wav: &wav,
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
        let wav = bundled_test_wav();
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
