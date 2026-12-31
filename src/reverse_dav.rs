use crate::client::Data;
use crate::port_forward_mux::{
    close_msg, open_msg, opened_msg, run_channel, FrameSink, Inbound, RecvWindow, SendCredit,
    CHANNEL_WINDOW, DATA_QUEUE_FRAMES, INITIAL_WINDOW, MAX_CHANNELS,
};
use base::message_proto::*;
use hbb_common::{
    log, timeout,
    tokio::{
        self,
        net::{TcpListener, TcpStream},
        sync::{mpsc, oneshot, watch},
        time::Instant,
    },
};
use std::{
    collections::HashMap,
    sync::{
        atomic::{AtomicI32, AtomicU16, Ordering},
        Arc, Mutex,
    },
};

pub const REVERSE_DAV_HOST: &str = "__desklink_dav__";
pub const REVERSE_ADB_HOST: &str = "__desklink_adb__";
const CONNECT_TIMEOUT_MS: u64 = 4000;

static LOCAL_DAV_PORT: AtomicU16 = AtomicU16::new(0);
static LOCAL_ADB_PORT: AtomicU16 = AtomicU16::new(0);

pub fn set_local_dav_port(port: u16) {
    LOCAL_DAV_PORT.store(port, Ordering::Relaxed);
    log::info!("reverse_dav: local WebDAV port set to {}", port);
}

pub fn local_dav_port() -> u16 {
    LOCAL_DAV_PORT.load(Ordering::Relaxed)
}

pub fn set_local_adb_port(port: u16) {
    LOCAL_ADB_PORT.store(port, Ordering::Relaxed);
    log::info!("reverse_dav: local ADB port set to {}", port);
}

pub fn local_adb_port() -> u16 {
    LOCAL_ADB_PORT.load(Ordering::Relaxed)
}

struct ChannelEntry {
    inbound: mpsc::UnboundedSender<Inbound>,
    credit: Arc<SendCredit>,
    window: Arc<Mutex<RecvWindow>>,
    opened: Option<oneshot::Sender<PortForwardOpened>>,
}

/// Client-side reverse WebDAV tunnel (runs on Android tablet / controller).
/// Accepts reverse channel `open` frames from the remote host and proxies them
/// to the local loopback WebDAV server on `127.0.0.1:<local_port>`.
pub struct ReverseDavClient {
    local_port: u16,
    sink: FrameSink,
    channels: Arc<Mutex<HashMap<i32, ChannelEntry>>>,
    teardown: watch::Sender<bool>,
}

impl ReverseDavClient {
    pub fn start(sender: mpsc::UnboundedSender<Data>) -> Option<Self> {
        let local_port = local_dav_port();
        let adb_port = local_adb_port();
        if local_port == 0 && adb_port == 0 {
            return None;
        }
        let (data_tx, mut data_rx) = mpsc::channel::<Message>(DATA_QUEUE_FRAMES);
        let (ctrl_tx, mut ctrl_rx) = mpsc::unbounded_channel::<Message>();
        let (teardown, mut teardown_rx) = watch::channel(false);

        let sender_bridge = sender.clone();
        tokio::spawn(async move {
            loop {
                tokio::select! {
                    biased;
                    _ = teardown_rx.changed() => break,
                    msg = ctrl_rx.recv() => {
                        match msg {
                            Some(m) => {
                                if sender_bridge.send(Data::Message(m)).is_err() {
                                    break;
                                }
                            }
                            None => break,
                        }
                    }
                    msg = data_rx.recv() => {
                        match msg {
                            Some(m) => {
                                if sender_bridge.send(Data::Message(m)).is_err() {
                                    break;
                                }
                            }
                            None => break,
                        }
                    }
                }
            }
        });

        let sink = FrameSink::Queued {
            data: data_tx,
            control: ctrl_tx,
        };
        if local_port > 0 {
            let _ = sink.send_control(open_msg(0, REVERSE_DAV_HOST, local_port as i32, CHANNEL_WINDOW));
            log::info!(
                "reverse_dav client announced local WebDAV port {}",
                local_port
            );
        }
        if adb_port > 0 {
            let _ = sink.send_control(open_msg(0, REVERSE_ADB_HOST, adb_port as i32, CHANNEL_WINDOW));
            log::info!(
                "reverse_dav client announced local ADB port {}",
                adb_port
            );
        }
        Some(Self {
            local_port,
            sink,
            channels: Arc::new(Mutex::new(HashMap::new())),
            teardown,
        })
    }

    pub fn handle(&mut self, frame: PortForwardChannel) {
        match frame.union {
            Some(port_forward_channel::Union::Open(open)) => {
                if open.channel_id <= 0 {
                    return;
                }
                let target_port = match open.host.as_str() {
                    REVERSE_DAV_HOST => {
                        let p = local_dav_port();
                        if p > 0 { p } else { self.local_port }
                    }
                    REVERSE_ADB_HOST => local_adb_port(),
                    _ => return,
                };
                if target_port == 0 {
                    let _ = self
                        .sink
                        .send_control(opened_msg(open.channel_id, false, "service not ready", 0));
                    return;
                }
                let id = open.channel_id;
                let (in_tx, in_rx) = mpsc::unbounded_channel();
                let credit = Arc::new(SendCredit::new(open.window));
                let window = Arc::new(Mutex::new(RecvWindow::new(CHANNEL_WINDOW)));
                {
                    let mut guard = self.channels.lock().unwrap();
                    if guard.len() >= MAX_CHANNELS || guard.contains_key(&id) {
                        let _ = self
                            .sink
                            .send_control(opened_msg(id, false, "channel limit", 0));
                        return;
                    }
                    guard.insert(
                        id,
                        ChannelEntry {
                            inbound: in_tx,
                            credit: credit.clone(),
                            window: window.clone(),
                            opened: None,
                        },
                    );
                }
                let local_port = target_port;
                let sink = self.sink.clone();
                let channels = self.channels.clone();
                let teardown_rx = self.teardown.subscribe();
                tokio::spawn(async move {
                    let connected = timeout(
                        CONNECT_TIMEOUT_MS,
                        TcpStream::connect(("127.0.0.1", local_port)),
                    )
                    .await;
                    let stream = match connected {
                        Ok(Ok(s)) => {
                            let _ = s.set_nodelay(true);
                            s
                        }
                        Ok(Err(e)) => {
                            let _ = sink.send_control(opened_msg(
                                id,
                                false,
                                &format!("connect failed: {e}"),
                                0,
                            ));
                            channels.lock().unwrap().remove(&id);
                            return;
                        }
                        Err(_) => {
                            let _ = sink.send_control(opened_msg(id, false, "connect timeout", 0));
                            channels.lock().unwrap().remove(&id);
                            return;
                        }
                    };
                    if sink
                        .send_control(opened_msg(id, true, "", CHANNEL_WINDOW))
                        .is_err()
                    {
                        channels.lock().unwrap().remove(&id);
                        return;
                    }
                    let (reader, writer) = stream.into_split();
                    run_channel(
                        id,
                        reader,
                        writer,
                        Vec::new(),
                        Vec::new(),
                        credit,
                        window,
                        in_rx,
                        sink,
                        teardown_rx,
                    )
                    .await;
                    channels.lock().unwrap().remove(&id);
                });
            }
            Some(port_forward_channel::Union::Data(d)) => {
                let len = d.data.len();
                let mut guard = self.channels.lock().unwrap();
                let Some(entry) = guard.get(&d.channel_id) else {
                    return;
                };
                let accepted = entry.window.lock().unwrap().accept(len);
                let delivered = accepted && entry.inbound.send(Inbound::Data(d.data)).is_ok();
                if !delivered {
                    if let Some(entry) = guard.remove(&d.channel_id) {
                        if !accepted {
                            entry.inbound.send(Inbound::Violation).ok();
                        }
                    }
                }
            }
            Some(port_forward_channel::Union::Close(c)) => {
                if let Some(entry) = self.channels.lock().unwrap().remove(&c.channel_id) {
                    entry.inbound.send(Inbound::Close).ok();
                }
            }
            Some(port_forward_channel::Union::WindowUpdate(u)) => {
                if let Some(entry) = self.channels.lock().unwrap().get(&u.channel_id) {
                    entry.credit.add(u.add);
                }
            }
            Some(port_forward_channel::Union::Opened(_)) | None => {}
            _ => {}
        }
    }

    pub fn close(&mut self) {
        let _ = self.sink.send_control(close_msg(0));
        let _ = self.teardown.send(true);
        self.channels.lock().unwrap().clear();
    }
}

impl Drop for ReverseDavClient {
    fn drop(&mut self) {
        self.close();
    }
}

/// Server-side reverse WebDAV mount manager (runs on controlled Linux host).
/// Listens on loopback `127.0.0.1:<ephemeral>`, forwards accepted connections
/// over `PortForwardChannel` to the client's local WebDAV server, and mounts
/// via `gio mount` + `~/DeskLink-Pad` symlink.
pub struct ReverseDavServer {
    tx: mpsc::UnboundedSender<(Instant, Arc<Message>)>,
    channels: Arc<Mutex<HashMap<i32, ChannelEntry>>>,
    next_id: Arc<AtomicI32>,
    active_port: Option<u16>,
    teardown: Option<watch::Sender<bool>>,
    active_adb_port: Option<u16>,
    adb_teardown: Option<watch::Sender<bool>>,
}

impl ReverseDavServer {
    pub fn new(tx: mpsc::UnboundedSender<(Instant, Arc<Message>)>) -> Self {
        Self {
            tx,
            channels: Arc::new(Mutex::new(HashMap::new())),
            next_id: Arc::new(AtomicI32::new(1)),
            active_port: None,
            teardown: None,
            active_adb_port: None,
            adb_teardown: None,
        }
    }

    pub fn handle(&mut self, frame: PortForwardChannel) {
        match frame.union {
            Some(port_forward_channel::Union::Open(open)) => {
                if open.channel_id == 0 && open.host == REVERSE_DAV_HOST {
                    self.start_listener();
                } else if open.channel_id == 0 && open.host == REVERSE_ADB_HOST {
                    self.start_adb_listener();
                }
            }
            Some(port_forward_channel::Union::Opened(opened)) => {
                let mut guard = self.channels.lock().unwrap();
                if let Some(entry) = guard.get_mut(&opened.channel_id) {
                    if let Some(tx) = entry.opened.take() {
                        let _ = tx.send(opened);
                    }
                }
            }
            Some(port_forward_channel::Union::Data(d)) => {
                let len = d.data.len();
                let mut guard = self.channels.lock().unwrap();
                let Some(entry) = guard.get(&d.channel_id) else {
                    return;
                };
                let accepted = entry.window.lock().unwrap().accept(len);
                let delivered = accepted && entry.inbound.send(Inbound::Data(d.data)).is_ok();
                if !delivered {
                    if let Some(entry) = guard.remove(&d.channel_id) {
                        if !accepted {
                            entry.inbound.send(Inbound::Violation).ok();
                        }
                    }
                }
            }
            Some(port_forward_channel::Union::Close(c)) => {
                if c.channel_id == 0 {
                    self.close_all();
                } else if let Some(entry) = self.channels.lock().unwrap().remove(&c.channel_id) {
                    entry.inbound.send(Inbound::Close).ok();
                }
            }
            Some(port_forward_channel::Union::WindowUpdate(u)) => {
                if let Some(entry) = self.channels.lock().unwrap().get(&u.channel_id) {
                    entry.credit.add(u.add);
                }
            }
            _ => {}
        }
    }

    fn start_listener(&mut self) {
        self.stop_dav_listener();
        let std_listener = match std::net::TcpListener::bind("127.0.0.1:0") {
            Ok(l) => {
                let _ = l.set_nonblocking(true);
                l
            }
            Err(e) => {
                log::error!("reverse_dav: failed to bind loopback listener: {}", e);
                return;
            }
        };
        let port = match std_listener.local_addr() {
            Ok(a) => a.port(),
            Err(e) => {
                log::error!("reverse_dav: failed to get listener port: {}", e);
                return;
            }
        };
        let listener = match TcpListener::from_std(std_listener) {
            Ok(l) => l,
            Err(e) => {
                log::error!("reverse_dav: failed to create tokio listener: {}", e);
                return;
            }
        };

        let (teardown_tx, mut teardown_rx) = watch::channel(false);
        self.active_port = Some(port);
        self.teardown = Some(teardown_tx.clone());

        let sink = FrameSink::Direct(self.tx.clone());
        let channels = self.channels.clone();
        let next_id = self.next_id.clone();

        log::info!("reverse_dav server listening on 127.0.0.1:{}", port);

        tokio::spawn(async move {
            loop {
                tokio::select! {
                    _ = teardown_rx.changed() => break,
                    res = listener.accept() => {
                        let Ok((stream, _)) = res else {
                            break;
                        };
                        let _ = stream.set_nodelay(true);
                        let id = next_id.fetch_add(1, Ordering::Relaxed);
                        let (in_tx, in_rx) = mpsc::unbounded_channel();
                        let (opened_tx, opened_rx) = oneshot::channel();
                        let credit = Arc::new(SendCredit::new(INITIAL_WINDOW));
                        let window = Arc::new(Mutex::new(RecvWindow::new(CHANNEL_WINDOW)));
                        {
                            let mut guard = channels.lock().unwrap();
                            if guard.len() >= MAX_CHANNELS {
                                continue;
                            }
                            guard.insert(id, ChannelEntry {
                                inbound: in_tx,
                                credit: credit.clone(),
                                window: window.clone(),
                                opened: Some(opened_tx),
                            });
                        }
                        if sink.send_control(open_msg(id, REVERSE_DAV_HOST, 0, CHANNEL_WINDOW)).is_err() {
                            channels.lock().unwrap().remove(&id);
                            break;
                        }
                        let sink_c = sink.clone();
                        let channels_c = channels.clone();
                        let td_c = teardown_tx.subscribe();
                        tokio::spawn(async move {
                            match timeout(CONNECT_TIMEOUT_MS, opened_rx).await {
                                Ok(Ok(opened)) if opened.success => {
                                    credit.raise_initial(opened.window);
                                    let (reader, writer) = stream.into_split();
                                    run_channel(
                                        id,
                                        reader,
                                        writer,
                                        Vec::new(),
                                        Vec::new(),
                                        credit,
                                        window,
                                        in_rx,
                                        sink_c,
                                        td_c,
                                    )
                                    .await;
                                }
                                _ => {
                                    let _ = sink_c.send_control(close_msg(id));
                                }
                            }
                            channels_c.lock().unwrap().remove(&id);
                        });
                    }
                }
            }
        });

        #[cfg(target_os = "linux")]
        spawn_linux_gio_mount(port);
    }

    fn start_adb_listener(&mut self) {
        self.stop_adb_listener();
        let std_listener = std::net::TcpListener::bind("127.0.0.1:15555")
            .or_else(|_| std::net::TcpListener::bind("127.0.0.1:0"));
        let std_listener = match std_listener {
            Ok(l) => {
                let _ = l.set_nonblocking(true);
                l
            }
            Err(e) => {
                log::error!("reverse_dav: failed to bind loopback ADB listener: {}", e);
                return;
            }
        };
        let port = match std_listener.local_addr() {
            Ok(a) => a.port(),
            Err(e) => {
                log::error!("reverse_dav: failed to get ADB listener port: {}", e);
                return;
            }
        };
        let listener = match TcpListener::from_std(std_listener) {
            Ok(l) => l,
            Err(e) => {
                log::error!("reverse_dav: failed to create tokio ADB listener: {}", e);
                return;
            }
        };

        let (teardown_tx, mut teardown_rx) = watch::channel(false);
        self.active_adb_port = Some(port);
        self.adb_teardown = Some(teardown_tx.clone());

        let sink = FrameSink::Direct(self.tx.clone());
        let channels = self.channels.clone();
        let next_id = self.next_id.clone();

        log::info!("reverse_dav server ADB tunnel listening on 127.0.0.1:{}", port);

        tokio::spawn(async move {
            loop {
                tokio::select! {
                    _ = teardown_rx.changed() => break,
                    res = listener.accept() => {
                        let Ok((stream, _)) = res else {
                            break;
                        };
                        let _ = stream.set_nodelay(true);
                        let id = next_id.fetch_add(1, Ordering::Relaxed);
                        let (in_tx, in_rx) = mpsc::unbounded_channel();
                        let (opened_tx, opened_rx) = oneshot::channel();
                        let credit = Arc::new(SendCredit::new(INITIAL_WINDOW));
                        let window = Arc::new(Mutex::new(RecvWindow::new(CHANNEL_WINDOW)));
                        {
                            let mut guard = channels.lock().unwrap();
                            if guard.len() >= MAX_CHANNELS {
                                continue;
                            }
                            guard.insert(id, ChannelEntry {
                                inbound: in_tx,
                                credit: credit.clone(),
                                window: window.clone(),
                                opened: Some(opened_tx),
                            });
                        }
                        if sink.send_control(open_msg(id, REVERSE_ADB_HOST, 0, CHANNEL_WINDOW)).is_err() {
                            channels.lock().unwrap().remove(&id);
                            break;
                        }
                        let sink_c = sink.clone();
                        let channels_c = channels.clone();
                        let td_c = teardown_tx.subscribe();
                        tokio::spawn(async move {
                            match timeout(CONNECT_TIMEOUT_MS, opened_rx).await {
                                Ok(Ok(opened)) if opened.success => {
                                    credit.raise_initial(opened.window);
                                    let (reader, writer) = stream.into_split();
                                    run_channel(
                                        id,
                                        reader,
                                        writer,
                                        Vec::new(),
                                        Vec::new(),
                                        credit,
                                        window,
                                        in_rx,
                                        sink_c,
                                        td_c,
                                    )
                                    .await;
                                }
                                _ => {
                                    let _ = sink_c.send_control(close_msg(id));
                                }
                            }
                            channels_c.lock().unwrap().remove(&id);
                        });
                    }
                }
            }
        });

        #[cfg(target_os = "linux")]
        spawn_linux_adb_connect(port);
    }

    fn stop_dav_listener(&mut self) {
        if let Some(td) = self.teardown.take() {
            let _ = td.send(true);
        }
        if let Some(port) = self.active_port.take() {
            #[cfg(target_os = "linux")]
            spawn_linux_gio_unmount(port);
            #[cfg(not(target_os = "linux"))]
            let _ = port;
        }
    }

    fn stop_adb_listener(&mut self) {
        if let Some(td) = self.adb_teardown.take() {
            let _ = td.send(true);
        }
        if let Some(port) = self.active_adb_port.take() {
            #[cfg(target_os = "linux")]
            spawn_linux_adb_disconnect(port);
            #[cfg(not(target_os = "linux"))]
            let _ = port;
        }
    }

    pub fn close_all(&mut self) {
        self.stop_dav_listener();
        self.stop_adb_listener();
        self.channels.lock().unwrap().clear();
    }
}

impl Drop for ReverseDavServer {
    fn drop(&mut self) {
        self.close_all();
    }
}

#[cfg(target_os = "linux")]
fn symlink_path() -> Option<std::path::PathBuf> {
    std::env::var_os("HOME").map(|h| std::path::PathBuf::from(h).join("DeskLink-Pad"))
}

#[cfg(target_os = "linux")]
async fn cleanup_stale_linux_gio_mounts(active_port: u16) {
    let Some(runtime_dir) = std::env::var_os("XDG_RUNTIME_DIR") else {
        return;
    };
    let gvfs_dir = std::path::PathBuf::from(runtime_dir).join("gvfs");
    let Ok(entries) = std::fs::read_dir(&gvfs_dir) else {
        return;
    };
    for entry in entries.flatten() {
        let name = entry.file_name().to_string_lossy().to_string();
        if !name.starts_with("dav:") || !name.contains("host=127.0.0.1") {
            continue;
        }
        let Some(port_part) = name.split(',').find_map(|seg| seg.strip_prefix("port=")) else {
            continue;
        };
        let Ok(old_port) = port_part.parse::<u16>() else {
            continue;
        };
        if old_port == active_port {
            continue;
        }
        let alive = matches!(
            timeout(150, TcpStream::connect(("127.0.0.1", old_port))).await,
            Ok(Ok(_))
        );
        if !alive {
            let old_uri = format!("dav://127.0.0.1:{}/", old_port);
            let _ = tokio::process::Command::new("gio")
                .args(["mount", "-u", "-f", &old_uri])
                .status()
                .await;
            log::info!("reverse_dav: cleaned stale mount {}", old_uri);
        }
    }
}

#[cfg(target_os = "linux")]
fn spawn_linux_gio_mount(port: u16) {
    tokio::spawn(async move {
        tokio::time::sleep(std::time::Duration::from_millis(150)).await;
        cleanup_stale_linux_gio_mounts(port).await;
        let uri = format!("dav://127.0.0.1:{}/", port);
        let status = tokio::process::Command::new("gio")
            .args(["mount", &uri])
            .status()
            .await;
        match status {
            Ok(s) if s.success() => {
                log::info!("reverse_dav: gio mounted {}", uri);
                if let (Some(runtime_dir), Some(link)) =
                    (std::env::var_os("XDG_RUNTIME_DIR"), symlink_path())
                {
                    let gvfs_dir = std::path::PathBuf::from(runtime_dir).join("gvfs");
                    let target_needle = format!("port={}", port);
                    if let Ok(entries) = std::fs::read_dir(&gvfs_dir) {
                        for entry in entries.flatten() {
                            let name = entry.file_name().to_string_lossy().to_string();
                            if name.starts_with("dav:")
                                && name.contains("127.0.0.1")
                                && name.contains(&target_needle)
                            {
                                if link.symlink_metadata().is_ok() {
                                    let _ = std::fs::remove_file(&link);
                                }
                                if let Err(e) = std::os::unix::fs::symlink(entry.path(), &link) {
                                    log::warn!("reverse_dav: failed to symlink {:?}: {}", link, e);
                                } else {
                                    log::info!("reverse_dav: linked {:?} -> {:?}", link, entry.path());
                                }
                                break;
                            }
                        }
                    }
                }
            }
            Ok(s) => log::warn!("reverse_dav: gio mount {} exited with {}", uri, s),
            Err(e) => log::warn!("reverse_dav: failed to spawn gio mount: {}", e),
        }
    });
}

#[cfg(target_os = "linux")]
fn spawn_linux_gio_unmount(port: u16) {
    let uri = format!("dav://127.0.0.1:{}/", port);
    if let Some(link) = symlink_path() {
        if let Ok(meta) = link.symlink_metadata() {
            if meta.file_type().is_symlink() {
                let _ = std::fs::remove_file(&link);
            }
        }
    }
    let _ = std::process::Command::new("gio")
        .args(["mount", "-u", "-f", &uri])
        .spawn();
}

#[cfg(target_os = "linux")]
fn spawn_linux_adb_connect(port: u16) {
    tokio::spawn(async move {
        tokio::time::sleep(std::time::Duration::from_millis(200)).await;
        let target = format!("127.0.0.1:{}", port);
        match tokio::process::Command::new("adb")
            .args(["connect", &target])
            .output()
            .await
        {
            Ok(out) => {
                let msg = String::from_utf8_lossy(&out.stdout);
                log::info!("reverse_dav: adb connect {} -> {}", target, msg.trim());
            }
            Err(e) => log::warn!("reverse_dav: failed to spawn adb connect: {}", e),
        }
    });
}

#[cfg(target_os = "linux")]
fn spawn_linux_adb_disconnect(port: u16) {
    let target = format!("127.0.0.1:{}", port);
    let _ = std::process::Command::new("adb")
        .args(["disconnect", &target])
        .spawn();
}
