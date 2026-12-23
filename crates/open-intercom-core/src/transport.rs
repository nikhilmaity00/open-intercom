//! Multi-path LAN/Hotspot UDP transport with broadcast & gateway probing.

use std::collections::HashSet;
use std::io;
use std::net::{Ipv4Addr, SocketAddr, SocketAddrV4, UdpSocket};

use open_intercom_proto::DEFAULT_PORT;

/// Common mobile hotspot gateway & Wi-Fi Direct broadcast IPs.
const HOTSPOT_GATEWAYS: [Ipv4Addr; 5] = [
    Ipv4Addr::new(192, 168, 43, 1),   // Android hotspot classic
    Ipv4Addr::new(192, 168, 49, 1),   // Android Wi-Fi Direct group owner
    Ipv4Addr::new(192, 168, 49, 255), // Android Wi-Fi Direct subnet broadcast
    Ipv4Addr::new(172, 20, 10, 1),    // iOS personal hotspot
    Ipv4Addr::new(192, 168, 137, 1),  // Windows mobile hotspot
];

/// Non-blocking UDP socket wrapper supporting LAN broadcast, hotspot gateway
/// probing, and learned unicast peer addresses.
pub struct UdpTransport {
    socket: UdpSocket,
    extra_targets: HashSet<SocketAddr>,
}

impl UdpTransport {
    /// Binds a non-blocking broadcast-capable UDP socket on `port` (pass `0` in tests).
    pub fn bind(port: u16) -> io::Result<Self> {
        let addr = SocketAddr::V4(SocketAddrV4::new(Ipv4Addr::UNSPECIFIED, port));
        let socket = UdpSocket::bind(addr)?;
        socket.set_broadcast(true)?;
        socket.set_nonblocking(true)?;
        Ok(Self {
            socket,
            extra_targets: HashSet::new(),
        })
    }

    pub fn local_port(&self) -> io::Result<u16> {
        Ok(self.socket.local_addr()?.port())
    }

    /// Adds a manual peer IP/port (e.g. from QR code or manual entry).
    pub fn add_manual_target(&mut self, addr: SocketAddr) {
        self.extra_targets.insert(addr);
    }

    /// Sends a discovery/announce packet to global broadcast, hotspot gateways,
    /// and any manually configured peer addresses.
    pub fn send_discovery(&self, data: &[u8], target_port: u16) {
        let bcast = SocketAddr::V4(SocketAddrV4::new(Ipv4Addr::BROADCAST, target_port));
        let _ = self.socket.send_to(data, bcast);

        for gw in HOTSPOT_GATEWAYS {
            let _ = self
                .socket
                .send_to(data, SocketAddr::V4(SocketAddrV4::new(gw, target_port)));
        }
        for &target in &self.extra_targets {
            let _ = self.socket.send_to(data, target);
        }
    }

    /// Sends a packet directly to a known list of unicast peer addresses.
    pub fn send_unicast(&self, data: &[u8], peers: &[SocketAddr]) {
        for &addr in peers {
            let _ = self.socket.send_to(data, addr);
        }
    }

    /// Drains all currently queued UDP datagrams without blocking.
    pub fn recv_all(&self) -> Vec<(Vec<u8>, SocketAddr)> {
        let mut out = Vec::new();
        let mut buf = [0u8; 2048];
        loop {
            match self.socket.recv_from(&mut buf) {
                Ok((len, src)) => out.push((buf[..len].to_vec(), src)),
                Err(err) if err.kind() == io::ErrorKind::WouldBlock => break,
                Err(_) => break,
            }
        }
        out
    }
}

/// Returns the default discovery port.
pub const fn default_port() -> u16 {
    DEFAULT_PORT
}
