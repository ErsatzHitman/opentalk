//! macOS transport to the running daemon.
use super::{DaemonPhase, IpcMsg};

pub struct SingleInstanceGuard(());
pub fn acquire_single_instance() -> Option<SingleInstanceGuard> { Some(SingleInstanceGuard(())) }
pub fn query_daemon_phase() -> Option<DaemonPhase> { None }
pub fn notify_daemon(_msg: IpcMsg) -> bool { false }
pub fn daemon_running() -> bool { false }
