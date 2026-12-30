//! Shared bridge runtime and modular Karga operator interface.
//! Legacy wire names and executable behavior deliberately remain compatible.
mod api;
mod auth;
mod automations;
mod capabilities;
mod bots;
mod branch_retries;
mod chat_pins;
mod cli;
mod compress;
mod config;
mod fcm;
mod identity;
mod install;
mod media;
mod metrics;
mod notifications;
mod observer;
mod pairing;
mod pairqr;
mod profile_guard;
mod proxy;
mod ratelimit;
mod runtime;
mod tailnet;
mod update;
mod wire;

pub mod devices;
pub mod dictation;
mod doctor;
pub mod hermes;
pub mod operator;
pub mod settings;
pub mod setup;
pub mod tui;
pub mod version;
pub use runtime::run_legacy;
