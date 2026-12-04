use hearport_spake2_provider as spake;
use jni::objects::{JByteArray, JClass};
use jni::sys::{jboolean, jbyteArray, jint, jlong, jlongArray};
use jni::JNIEnv;
use rand::Rng;
use std::net::SocketAddr;
use std::ptr;
use zeroize::Zeroizing;

// Both packet adapters carry a single fixed path. These addresses are labels
// for quiche's path state; neither is used to open a socket.
const LOCAL: &str = "127.0.0.1:52138";
const PEER: &str = "127.0.0.1:52137";
const MAX_UDP: usize = 1350;

struct Client {
    connection: quiche::Connection,
    local: SocketAddr,
    peer: SocketAddr,
}

fn create() -> Result<Client, quiche::Error> {
    let local = LOCAL.parse().expect("fixed local address");
    let peer = PEER.parse().expect("fixed peer address");
    let mut config = quiche::Config::new(quiche::PROTOCOL_VERSION)?;
    config.set_application_protos(&[b"hearport/1"])?;
    // Windows uses a self-signed certificate. The session layer checks its
    // exact SPKI before any application stream reads or writes are enabled.
    config.verify_peer(false);
    config.enable_dgram(true, 128, 8);
    config.enable_pacing(false);
    config.set_disable_active_migration(true);
    config.set_max_idle_timeout(8_000);
    config.set_max_recv_udp_payload_size(MAX_UDP);
    config.set_max_send_udp_payload_size(MAX_UDP);
    config.set_initial_max_data(2_097_152);
    config.set_initial_max_stream_data_bidi_local(131_072);
    config.set_initial_max_stream_data_uni(262_144);
    config.set_initial_max_streams_uni(32);
    let mut source_id = [0; 16];
    rand::rng().fill_bytes(&mut source_id);
    let id = quiche::ConnectionId::from_ref(&source_id);
    let connection = quiche::connect(None, &id, local, peer, &mut config)?;
    Ok(Client {
        connection,
        local,
        peer,
    })
}

// A handle belongs to a single Kotlin transport thread until that thread closes it.
fn client(handle: jlong) -> &'static mut Client {
    unsafe { &mut *(handle as *mut Client) }
}

fn bytes(env: &mut JNIEnv, value: &[u8]) -> jbyteArray {
    match env.byte_array_from_slice(value) {
        Ok(array) => array.into_raw(),
        Err(_) => ptr::null_mut(),
    }
}

fn failure(env: &mut JNIEnv, reason: impl std::fmt::Display) {
    let _ = env.throw_new("java/io/IOException", reason.to_string());
}

#[no_mangle]
pub extern "system" fn Java_com_hearport_android_NativeQuic_open(
    mut env: JNIEnv,
    _: JClass,
) -> jlong {
    match create() {
        Ok(client) => Box::into_raw(Box::new(client)) as jlong,
        Err(error) => {
            failure(&mut env, error);
            0
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_hearport_android_NativeQuic_free(
    _: JNIEnv,
    _: JClass,
    handle: jlong,
) {
    unsafe { drop(Box::from_raw(handle as *mut Client)) };
}

#[no_mangle]
pub extern "system" fn Java_com_hearport_android_NativeQuic_tick(
    _: JNIEnv,
    _: JClass,
    handle: jlong,
) -> jint {
    let conn = &mut client(handle).connection;
    if conn.timeout().is_some_and(|duration| duration.is_zero()) {
        conn.on_timeout();
    }
    if conn.is_closed() || conn.is_draining() {
        -1
    } else if conn.is_established() {
        1
    } else {
        0
    }
}

#[no_mangle]
pub extern "system" fn Java_com_hearport_android_NativeQuic_peerCertificate(
    mut env: JNIEnv,
    _: JClass,
    handle: jlong,
) -> jbyteArray {
    let conn = &client(handle).connection;
    if conn.application_proto() != b"hearport/1" || conn.dgram_max_writable_len().is_none() {
        failure(
            &mut env,
            "HearPort ALPN or QUIC DATAGRAM negotiation failed",
        );
        return ptr::null_mut();
    }
    match conn.peer_cert() {
        Some(cert) => bytes(&mut env, cert),
        None => {
            failure(&mut env, "Windows did not present a certificate");
            ptr::null_mut()
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_hearport_android_NativeQuic_acceptPacket(
    mut env: JNIEnv,
    _: JClass,
    handle: jlong,
    input: JByteArray,
) {
    let client = client(handle);
    let Ok(mut packet) = env.convert_byte_array(input) else {
        return;
    };
    let route = quiche::RecvInfo {
        from: client.peer,
        to: client.local,
    };
    match client.connection.recv(&mut packet, route) {
        Ok(_) | Err(quiche::Error::Done) => (),
        Err(error) => failure(&mut env, error),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_hearport_android_NativeQuic_nextPacket(
    mut env: JNIEnv,
    _: JClass,
    handle: jlong,
) -> jbyteArray {
    let mut packet = [0; MAX_UDP];
    match client(handle).connection.send(&mut packet) {
        Ok((length, _)) => bytes(&mut env, &packet[..length]),
        Err(quiche::Error::Done) => ptr::null_mut(),
        Err(error) => {
            failure(&mut env, error);
            ptr::null_mut()
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_hearport_android_NativeQuic_readableStreams(
    env: JNIEnv,
    _: JClass,
    handle: jlong,
) -> jlongArray {
    let streams: Vec<jlong> = client(handle)
        .connection
        .readable()
        .map(|id| id as jlong)
        .collect();
    let Ok(array) = env.new_long_array(streams.len() as jint) else {
        return ptr::null_mut();
    };
    if env.set_long_array_region(&array, 0, &streams).is_err() {
        return ptr::null_mut();
    }
    array.into_raw()
}

#[no_mangle]
pub extern "system" fn Java_com_hearport_android_NativeQuic_readStream(
    mut env: JNIEnv,
    _: JClass,
    handle: jlong,
    stream: jlong,
) -> jbyteArray {
    let mut buffer = [0; 8192];
    match client(handle)
        .connection
        .stream_recv(stream as u64, &mut buffer)
    {
        Ok((length, fin)) => {
            // Byte zero transports FIN independently of the record bytes.
            let mut chunk = Vec::with_capacity(length + 1);
            chunk.push(u8::from(fin));
            chunk.extend_from_slice(&buffer[..length]);
            bytes(&mut env, &chunk)
        }
        Err(quiche::Error::StreamReset(_)) if stream != 0 => bytes(&mut env, &[2]),
        Err(quiche::Error::Done) => ptr::null_mut(),
        Err(error) => {
            failure(&mut env, error);
            ptr::null_mut()
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_hearport_android_NativeQuic_writeControl(
    mut env: JNIEnv,
    _: JClass,
    handle: jlong,
    input: JByteArray,
    offset: jint,
) -> jint {
    let Ok(data) = env.convert_byte_array(input) else {
        return -1;
    };
    let Some(pending) = data.get(offset as usize..) else {
        return -1;
    };
    match client(handle).connection.stream_send(0, pending, false) {
        Ok(length) => length as jint,
        Err(quiche::Error::Done) => 0,
        Err(error) => {
            failure(&mut env, error);
            -1
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_hearport_android_NativeQuic_readDatagram(
    mut env: JNIEnv,
    _: JClass,
    handle: jlong,
) -> jbyteArray {
    let mut packet = [0; MAX_UDP];
    match client(handle).connection.dgram_recv(&mut packet) {
        Ok(length) => bytes(&mut env, &packet[..length]),
        Err(quiche::Error::Done) => ptr::null_mut(),
        Err(error) => {
            failure(&mut env, error);
            ptr::null_mut()
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_hearport_android_NativeQuic_end(
    _: JNIEnv,
    _: JClass,
    handle: jlong,
) {
    let _ = client(handle).connection.close(true, 0, b"");
}

struct Pairing {
    session: *mut spake::hearport_spake2_session,
    output: *mut spake::hearport_spake2_output,
}

impl Drop for Pairing {
    fn drop(&mut self) {
        spake::hearport_spake2_session_free(self.session);
        spake::hearport_spake2_output_free(self.output);
    }
}

#[no_mangle]
pub extern "system" fn Java_com_hearport_android_NativeQuic_beginPairing(
    env: JNIEnv,
    _: JClass,
    pin: JByteArray,
    spki: JByteArray,
    point: JByteArray,
) -> jlong {
    let (Ok(pin), Ok(spki)) = (env.convert_byte_array(pin), env.convert_byte_array(spki)) else {
        return 0;
    };
    let pin = Zeroizing::new(pin);
    if spki.len() != 32 {
        return 0;
    }
    let mut identity = b"HearPort-Windows-v1\0".to_vec();
    identity.extend_from_slice(&spki);
    let receiver = b"HearPort-Receiver-v1";
    let mut scalar = Zeroizing::new([0u8; 32]);
    let mut point_data = [0; 65];
    let mut session = ptr::null_mut();
    if spake::hearport_spake2_pin_to_scalar(pin.as_ptr(), pin.len(), scalar.as_mut_ptr()) != 0
        || spake::hearport_spake2_begin(
            2,
            scalar.as_ptr(),
            identity.as_ptr(),
            identity.len(),
            receiver.as_ptr(),
            receiver.len(),
            point_data.as_mut_ptr(),
            &mut session,
        ) != 0
    {
        return 0;
    }
    let pairing = Pairing {
        session,
        output: ptr::null_mut(),
    };
    let signed = point_data.map(|value| value as i8);
    if env.set_byte_array_region(point, 0, &signed).is_err() {
        return 0;
    }
    Box::into_raw(Box::new(pairing)) as jlong
}

#[no_mangle]
pub extern "system" fn Java_com_hearport_android_NativeQuic_finishPairing(
    mut env: JNIEnv,
    _: JClass,
    handle: jlong,
    peer: JByteArray,
) -> jbyteArray {
    let Ok(peer) = env.convert_byte_array(peer) else {
        return ptr::null_mut();
    };
    let pairing = unsafe { &mut *(handle as *mut Pairing) };
    if pairing.session.is_null() {
        return ptr::null_mut();
    }
    let session = std::mem::replace(&mut pairing.session, ptr::null_mut());
    let mut confirmation = [0; 32];
    if spake::hearport_spake2_finish(
        session,
        peer.as_ptr(),
        peer.len(),
        &mut pairing.output,
        confirmation.as_mut_ptr(),
    ) != 0
    {
        return ptr::null_mut();
    }
    bytes(&mut env, &confirmation)
}

#[no_mangle]
pub extern "system" fn Java_com_hearport_android_NativeQuic_verifyPairing(
    env: JNIEnv,
    _: JClass,
    handle: jlong,
    input: JByteArray,
) -> jboolean {
    let Ok(input) = env.convert_byte_array(input) else {
        return 0;
    };
    if input.len() != 32 {
        return 0;
    }
    let pairing = unsafe { &*(handle as *const Pairing) };
    (spake::hearport_spake2_verify_confirmation(pairing.output, input.as_ptr()) == 0) as jboolean
}

#[no_mangle]
pub extern "system" fn Java_com_hearport_android_NativeQuic_freePairing(
    _: JNIEnv,
    _: JClass,
    handle: jlong,
) {
    unsafe { drop(Box::from_raw(handle as *mut Pairing)) };
}

#[no_mangle]
pub extern "system" fn Java_com_hearport_android_NativeQuic_openOpus(
    mut env: JNIEnv,
    _: JClass,
) -> jlong {
    let mut error = 0;
    let decoder = unsafe { opusic_sys::opus_decoder_create(48_000, 2, &mut error) };
    if decoder.is_null() || error != 0 {
        failure(
            &mut env,
            format!("Opus decoder initialization failed ({error})"),
        );
        0
    } else {
        decoder as jlong
    }
}

#[no_mangle]
pub extern "system" fn Java_com_hearport_android_NativeQuic_decodeOpus(
    env: JNIEnv,
    _: JClass,
    handle: jlong,
    input: JByteArray,
    frames: jint,
) -> jni::sys::jfloatArray {
    if !matches!(frames, 120 | 240 | 480) {
        return ptr::null_mut();
    }
    let Ok(packet) = env.convert_byte_array(input) else {
        return ptr::null_mut();
    };
    let data = if packet.is_empty() {
        ptr::null()
    } else {
        packet.as_ptr()
    };
    let mut samples = [0.0f32; 960];
    let count = unsafe {
        opusic_sys::opus_decode_float(
            handle as *mut opusic_sys::OpusDecoder,
            data,
            packet.len() as i32,
            samples.as_mut_ptr(),
            frames,
            0,
        )
    };
    if count != frames {
        return ptr::null_mut();
    }
    let size = count * 2;
    let Ok(array) = env.new_float_array(size) else {
        return ptr::null_mut();
    };
    if env
        .set_float_array_region(&array, 0, &samples[..size as usize])
        .is_err()
    {
        return ptr::null_mut();
    }
    array.into_raw()
}

#[no_mangle]
pub extern "system" fn Java_com_hearport_android_NativeQuic_freeOpus(
    _: JNIEnv,
    _: JClass,
    handle: jlong,
) {
    unsafe { opusic_sys::opus_decoder_destroy(handle as *mut opusic_sys::OpusDecoder) }
}
