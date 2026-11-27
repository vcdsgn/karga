fn main() -> std::process::ExitCode {
    match karga_core::operator::run(std::env::args().skip(1).collect()) {
        Ok(()) => std::process::ExitCode::SUCCESS,
        Err(error) => {
            eprintln!("karga: {error}");
            std::process::ExitCode::FAILURE
        }
    }
}
