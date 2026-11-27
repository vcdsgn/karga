//! Compatibility entry point; keep the installed legacy executable working.
#[tokio::main]
async fn main() -> anyhow::Result<()> {
    karga_core::run_legacy(std::env::args().skip(1).collect()).await
}
