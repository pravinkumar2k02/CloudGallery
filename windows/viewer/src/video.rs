//! Video playback through the Windows Media Foundation media engine.
//!
//! The engine decodes and plays the sound itself. Its input is an `IStream` that reads straight
//! from the decrypting reader, so nothing is ever written to disk. Frames are copied out of the
//! engine through a Direct3D texture and handed to the UI as plain images.

use eframe::egui::{self, ColorImage};
use crate::mp4;
use ptg_core::object::{FileSource, ObjectReader, ReadAt};
use std::cell::Cell;
use std::ffi::c_void;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, Once, OnceLock, mpsc};
use std::time::{Duration, Instant};
use windows::Win32::Foundation::{E_FAIL, E_INVALIDARG, E_NOTIMPL, HMODULE, RECT, S_FALSE, S_OK, STG_E_ACCESSDENIED};
use windows::Win32::Graphics::Direct3D::{D3D_DRIVER_TYPE_HARDWARE, D3D_DRIVER_TYPE_WARP};
use windows::Win32::Graphics::Direct3D10::ID3D10Multithread;
use windows::Win32::Graphics::Direct3D11::{
    D3D11_BIND_RENDER_TARGET, D3D11_BIND_SHADER_RESOURCE, D3D11_CPU_ACCESS_READ, D3D11_CREATE_DEVICE_BGRA_SUPPORT,
    D3D11_CREATE_DEVICE_VIDEO_SUPPORT, D3D11_MAP_READ, D3D11_MAPPED_SUBRESOURCE, D3D11_SDK_VERSION, D3D11_TEXTURE2D_DESC,
    D3D11_USAGE_DEFAULT, D3D11_USAGE_STAGING, D3D11CreateDevice, ID3D11Device, ID3D11DeviceContext, ID3D11Texture2D,
};
use windows::Win32::Graphics::Dxgi::Common::{DXGI_FORMAT_B8G8R8A8_UNORM, DXGI_SAMPLE_DESC};
use windows::Win32::Media::MediaFoundation::{
    CLSID_MFMediaEngineClassFactory, IMFAttributes, IMFByteStream, IMFDXGIDeviceManager, IMFMediaEngine,
    IMFMediaEngineClassFactory, IMFMediaEngineEx, IMFMediaEngineNotify, IMFMediaEngineNotify_Impl, MF_BYTESTREAM_CONTENT_TYPE,
    MF_E_TOPO_CODEC_NOT_FOUND, MF_E_UNSUPPORTED_BYTESTREAM_TYPE, MF_MEDIA_ENGINE_CALLBACK, MF_MEDIA_ENGINE_DXGI_MANAGER,
    MF_MEDIA_ENGINE_EVENT_CANPLAY, MF_MEDIA_ENGINE_EVENT_ERROR, MF_MEDIA_ENGINE_EVENT_FIRSTFRAMEREADY,
    MF_MEDIA_ENGINE_EVENT_LOADEDDATA, MF_MEDIA_ENGINE_EVENT_LOADEDMETADATA, MF_MEDIA_ENGINE_EVENT_SEEKED,
    MF_MEDIA_ENGINE_VIDEO_OUTPUT_FORMAT, MF_VERSION, MFCreateAttributes, MFCreateDXGIDeviceManager,
    MFCreateMFByteStreamOnStream, MFSTARTUP_FULL, MFStartup,
};
use windows::Win32::System::Com::{
    CLSCTX_INPROC_SERVER, COINIT_MULTITHREADED, CoCreateInstance, CoInitializeEx, ISequentialStream_Impl, IStream,
    IStream_Impl, LOCKTYPE, STATFLAG, STATSTG, STGC, STGTY_STREAM, STREAM_SEEK, STREAM_SEEK_CUR, STREAM_SEEK_END,
    STREAM_SEEK_SET,
};
use windows::core::{BSTR, HRESULT, IUnknown, Interface, implement};

/// Longest side of the frames handed to the UI; larger videos are scaled down while copying.
const MAX_FRAME_SIDE: u32 = 1920;

/// What the player is doing.
#[derive(Clone, Debug, PartialEq)]
pub enum PlayState {
    /// Opening the file.
    Loading,
    /// Playing.
    Playing,
    /// Paused.
    Paused,
    /// Reached the end.
    Ended,
    /// Could not be played.
    Failed(String),
}

/// A source of bytes that can be read at any offset from any thread.
pub trait RandomRead: Send + Sync + 'static {
    /// Total length in bytes.
    fn len(&self) -> u64;
    /// True when there are no bytes.
    fn is_empty(&self) -> bool {
        self.len() == 0
    }
    /// Reads up to `buf.len()` bytes at `offset`; returns 0 at the end.
    fn read_some(&self, offset: u64, buf: &mut [u8]) -> std::io::Result<usize>;
}

impl RandomRead for ObjectReader {
    fn len(&self) -> u64 {
        self.size()
    }
    fn read_some(&self, offset: u64, buf: &mut [u8]) -> std::io::Result<usize> {
        self.read_at(offset, buf).map_err(|e| std::io::Error::other(e.to_string()))
    }
}

impl RandomRead for FileSource {
    fn len(&self) -> u64 {
        ReadAt::len(self)
    }
    fn read_some(&self, offset: u64, buf: &mut [u8]) -> std::io::Result<usize> {
        let remaining = ReadAt::len(self).saturating_sub(offset);
        let count = (buf.len() as u64).min(remaining) as usize;
        self.read_exact_at(offset, &mut buf[..count])?;
        Ok(count)
    }
}

// ---------------------------------------------------------------------------------------------
// The IStream that feeds the media engine.
// ---------------------------------------------------------------------------------------------

/// Wraps a source and remembers whether any read failed, to tell a broken connection from a video
/// Windows cannot decode.
struct Tracked {
    inner: Arc<dyn RandomRead>,
    failed: Arc<AtomicBool>,
}

impl RandomRead for Tracked {
    fn len(&self) -> u64 {
        self.inner.len()
    }
    fn read_some(&self, offset: u64, buf: &mut [u8]) -> std::io::Result<usize> {
        let result = self.inner.read_some(offset, buf);
        if result.is_err() {
            self.failed.store(true, Ordering::Relaxed);
        }
        result
    }
}

#[implement(IStream)]
struct ReadStream {
    source: Arc<dyn RandomRead>,
    position: Mutex<u64>,
    /// Offsets of rotation matrices that the engine must see as the identity.
    hidden_matrices: Vec<u64>,
}

/// Overwrites any hidden rotation matrix that lies within `buf`, which was read at `offset`.
fn hide_matrices(matrices: &[u64], offset: u64, buf: &mut [u8]) {
    let identity = mp4::identity_bytes();
    let end = offset + buf.len() as u64;
    for &at in matrices {
        let matrix_end = at + identity.len() as u64;
        if at >= end || matrix_end <= offset {
            continue;
        }
        let from = at.max(offset);
        let to = matrix_end.min(end);
        let target = (from - offset) as usize..(to - offset) as usize;
        let replacement = (from - at) as usize..(to - at) as usize;
        buf[target].copy_from_slice(&identity[replacement]);
    }
}

impl ISequentialStream_Impl for ReadStream_Impl {
    fn Read(&self, pv: *mut c_void, cb: u32, pcbread: *mut u32) -> HRESULT {
        if !pcbread.is_null() {
            unsafe { *pcbread = 0 };
        }
        if pv.is_null() && cb > 0 {
            return E_INVALIDARG;
        }
        let Ok(mut position) = self.position.lock() else { return E_FAIL };
        // SAFETY: the caller promises `pv` points at `cb` writable bytes.
        let buf = if cb == 0 { &mut [][..] } else { unsafe { std::slice::from_raw_parts_mut(pv.cast::<u8>(), cb as usize) } };
        let mut done = 0usize;
        while done < buf.len() {
            match self.source.read_some(*position + done as u64, &mut buf[done..]) {
                Ok(0) => break,
                Ok(n) => done += n,
                Err(error) => {
                    log::warn!("video read failed: {error}");
                    return E_FAIL;
                }
            }
        }
        hide_matrices(&self.hidden_matrices, *position, &mut buf[..done]);
        *position += done as u64;
        if !pcbread.is_null() {
            unsafe { *pcbread = done as u32 };
        }
        S_OK
    }

    fn Write(&self, _pv: *const c_void, _cb: u32, _pcbwritten: *mut u32) -> HRESULT {
        STG_E_ACCESSDENIED
    }
}

impl IStream_Impl for ReadStream_Impl {
    fn Seek(&self, dlibmove: i64, dworigin: STREAM_SEEK, plibnewposition: *mut u64) -> windows::core::Result<()> {
        let mut position = self.position.lock().map_err(|_| windows::core::Error::from(E_FAIL))?;
        let base: i128 = match dworigin {
            STREAM_SEEK_SET => 0,
            STREAM_SEEK_CUR => i128::from(*position),
            STREAM_SEEK_END => i128::from(self.source.len()),
            _ => return Err(E_INVALIDARG.into()),
        };
        let target = base + i128::from(dlibmove);
        if target < 0 {
            return Err(E_INVALIDARG.into());
        }
        *position = target as u64;
        if !plibnewposition.is_null() {
            unsafe { *plibnewposition = *position };
        }
        Ok(())
    }

    fn SetSize(&self, _size: u64) -> windows::core::Result<()> {
        Err(E_NOTIMPL.into())
    }

    fn CopyTo(&self, _stream: windows::core::Ref<IStream>, _cb: u64, _read: *mut u64, _written: *mut u64) -> windows::core::Result<()> {
        Err(E_NOTIMPL.into())
    }

    fn Commit(&self, _flags: &STGC) -> windows::core::Result<()> {
        Ok(())
    }

    fn Revert(&self) -> windows::core::Result<()> {
        Err(E_NOTIMPL.into())
    }

    fn LockRegion(&self, _offset: u64, _cb: u64, _kind: &LOCKTYPE) -> windows::core::Result<()> {
        Err(E_NOTIMPL.into())
    }

    fn UnlockRegion(&self, _offset: u64, _cb: u64, _kind: u32) -> windows::core::Result<()> {
        Err(E_NOTIMPL.into())
    }

    fn Stat(&self, pstatstg: *mut STATSTG, _flag: &STATFLAG) -> windows::core::Result<()> {
        if pstatstg.is_null() {
            return Err(E_INVALIDARG.into());
        }
        // SAFETY: an all-zero STATSTG is valid (no name, no times) and the pointer is non-null.
        unsafe {
            let mut stat: STATSTG = std::mem::zeroed();
            stat.r#type = STGTY_STREAM.0 as u32;
            stat.cbSize = self.source.len();
            *pstatstg = stat;
        }
        Ok(())
    }

    fn Clone(&self) -> windows::core::Result<IStream> {
        Err(E_NOTIMPL.into())
    }
}

// ---------------------------------------------------------------------------------------------
// Events from the media engine, which arrive on its own threads.
// ---------------------------------------------------------------------------------------------

#[derive(Default)]
struct Shared {
    inner: Mutex<Inner>,
}

#[derive(Default)]
struct Inner {
    ready: bool,
    frame_pending: bool,
    error: Option<String>,
}

#[implement(IMFMediaEngineNotify)]
struct Notify {
    shared: Arc<Shared>,
    ctx: egui::Context,
}

impl IMFMediaEngineNotify_Impl for Notify_Impl {
    fn EventNotify(&self, event: u32, param1: usize, param2: u32) -> windows::core::Result<()> {
        if let Ok(mut state) = self.shared.inner.lock() {
            let is = |code: windows::Win32::Media::MediaFoundation::MF_MEDIA_ENGINE_EVENT| event == code.0 as u32;
            if is(MF_MEDIA_ENGINE_EVENT_LOADEDMETADATA) || is(MF_MEDIA_ENGINE_EVENT_LOADEDDATA) || is(MF_MEDIA_ENGINE_EVENT_CANPLAY) {
                state.ready = true;
            } else if is(MF_MEDIA_ENGINE_EVENT_FIRSTFRAMEREADY) || is(MF_MEDIA_ENGINE_EVENT_SEEKED) {
                state.ready = true;
                state.frame_pending = true;
            } else if is(MF_MEDIA_ENGINE_EVENT_ERROR) {
                state.error = Some(describe_error(param1, HRESULT(param2 as i32)));
            }
        }
        self.ctx.request_repaint();
        Ok(())
    }
}

fn describe_error(kind: usize, code: HRESULT) -> String {
    if code == MF_E_TOPO_CODEC_NOT_FOUND {
        return "Windows has no decoder for this video. HEVC (H.265) videos need the free \"HEVC Video Extensions\" from the Microsoft Store. You can still save a copy.".into();
    }
    if code == MF_E_UNSUPPORTED_BYTESTREAM_TYPE || kind == 4 {
        return "Windows cannot play this kind of video file. You can still save a copy.".into();
    }
    format!("This video could not be played (media engine error {kind}, code 0x{:08X}). You can still save a copy.", code.0 as u32)
}

// ---------------------------------------------------------------------------------------------
// Direct3D plumbing.
// ---------------------------------------------------------------------------------------------

/// Makes sure COM is usable on this thread. The UI thread already has it (winit sets it up, and
/// asking for another mode there is refused harmlessly); worker threads get the multithreaded kind.
fn ensure_com() {
    thread_local! {
        static DONE: Cell<bool> = const { Cell::new(false) };
    }
    DONE.with(|done| {
        if !done.get() {
            // SAFETY: plain COM initialisation of the calling thread, never undone on purpose.
            let _ = unsafe { CoInitializeEx(None, COINIT_MULTITHREADED) };
            done.set(true);
        }
    });
}

fn start_media_foundation() -> Result<(), String> {
    static START: Once = Once::new();
    static RESULT: OnceLock<String> = OnceLock::new();
    START.call_once(|| unsafe {
        if let Err(error) = MFStartup(MF_VERSION, MFSTARTUP_FULL) {
            let _ = RESULT.set(format!("Media Foundation did not start: {error}"));
        }
    });
    match RESULT.get() {
        Some(message) => Err(message.clone()),
        None => Ok(()),
    }
}

fn create_device() -> windows::core::Result<(ID3D11Device, ID3D11DeviceContext)> {
    let flags = D3D11_CREATE_DEVICE_BGRA_SUPPORT | D3D11_CREATE_DEVICE_VIDEO_SUPPORT;
    let mut last = None;
    for driver in [D3D_DRIVER_TYPE_HARDWARE, D3D_DRIVER_TYPE_WARP] {
        let mut device = None;
        let mut context = None;
        let result = unsafe {
            D3D11CreateDevice(None, driver, HMODULE::default(), flags, None, D3D11_SDK_VERSION, Some(&mut device), None, Some(&mut context))
        };
        match (result, device, context) {
            (Ok(()), Some(device), Some(context)) => return Ok((device, context)),
            (Err(error), ..) => last = Some(error),
            _ => last = Some(E_FAIL.into()),
        }
    }
    Err(last.unwrap_or_else(|| E_FAIL.into()))
}

struct Frames {
    render: ID3D11Texture2D,
    staging: ID3D11Texture2D,
    width: u32,
    height: u32,
}

fn create_frames(device: &ID3D11Device, width: u32, height: u32) -> windows::core::Result<Frames> {
    let mut desc = D3D11_TEXTURE2D_DESC {
        Width: width,
        Height: height,
        MipLevels: 1,
        ArraySize: 1,
        Format: DXGI_FORMAT_B8G8R8A8_UNORM,
        SampleDesc: DXGI_SAMPLE_DESC { Count: 1, Quality: 0 },
        Usage: D3D11_USAGE_DEFAULT,
        BindFlags: (D3D11_BIND_RENDER_TARGET.0 | D3D11_BIND_SHADER_RESOURCE.0) as u32,
        CPUAccessFlags: 0,
        MiscFlags: 0,
    };
    let mut render = None;
    unsafe { device.CreateTexture2D(&desc, None, Some(&mut render))? };
    desc.Usage = D3D11_USAGE_STAGING;
    desc.BindFlags = 0;
    desc.CPUAccessFlags = D3D11_CPU_ACCESS_READ.0 as u32;
    let mut staging = None;
    unsafe { device.CreateTexture2D(&desc, None, Some(&mut staging))? };
    Ok(Frames {
        render: render.ok_or_else(|| windows::core::Error::from(E_FAIL))?,
        staging: staging.ok_or_else(|| windows::core::Error::from(E_FAIL))?,
        width,
        height,
    })
}

// ---------------------------------------------------------------------------------------------
// The player.
// ---------------------------------------------------------------------------------------------

/// A video being played.
pub struct VideoPlayer {
    engine: IMFMediaEngine,
    device: ID3D11Device,
    context: ID3D11DeviceContext,
    frames: Option<Frames>,
    shared: Arc<Shared>,
    volume: f32,
    /// Clockwise degrees applied to every frame so it appears upright.
    rotation: u32,
    /// Set when reading the file failed at any point.
    failed: Arc<AtomicBool>,
    _manager: IMFDXGIDeviceManager,
    _stream: IStream,
}

impl VideoPlayer {
    /// Opens a decrypted video; playback starts by itself.
    pub fn new(reader: Arc<ObjectReader>, name: &str, ctx: &egui::Context) -> Result<Self, String> {
        Self::from_source(reader, name, ctx)
    }

    /// Opens any readable source as a video.
    pub fn from_source(source: Arc<dyn RandomRead>, name: &str, ctx: &egui::Context) -> Result<Self, String> {
        ensure_com();
        start_media_foundation()?;
        Self::build(source, name, ctx, false).map_err(|error| format!("The video player could not start: {error}"))
    }

    /// Opens a video without sound or a window, only to look at its frames.
    fn probe(source: Arc<dyn RandomRead>, name: &str) -> Result<Self, String> {
        ensure_com();
        start_media_foundation()?;
        Self::build(source, name, &egui::Context::default(), true).map_err(|error| format!("The video engine could not start: {error}"))
    }

    /// True if reading the file failed at any point (a lost connection, say), as opposed to the
    /// content being something Windows cannot play.
    pub fn read_failed(&self) -> bool {
        self.failed.load(Ordering::Relaxed)
    }

    fn build(source: Arc<dyn RandomRead>, name: &str, ctx: &egui::Context, silent: bool) -> windows::core::Result<Self> {
        let failed = Arc::new(AtomicBool::new(false));
        let source: Arc<dyn RandomRead> = Arc::new(Tracked { inner: source, failed: Arc::clone(&failed) });
        let (device, context) = create_device()?;
        if let Ok(multithread) = device.cast::<ID3D10Multithread>() {
            unsafe {
                let _ = multithread.SetMultithreadProtected(true);
            }
        }
        let mut token = 0u32;
        let mut manager = None;
        unsafe { MFCreateDXGIDeviceManager(&mut token, &mut manager)? };
        let manager = manager.ok_or_else(|| windows::core::Error::from(E_FAIL))?;
        unsafe { manager.ResetDevice(&device, token)? };

        let shared = Arc::new(Shared::default());
        let notify: IMFMediaEngineNotify = Notify { shared: Arc::clone(&shared), ctx: ctx.clone() }.into();

        let mut attributes: Option<IMFAttributes> = None;
        unsafe { MFCreateAttributes(&mut attributes, 3)? };
        let attributes = attributes.ok_or_else(|| windows::core::Error::from(E_FAIL))?;
        unsafe {
            attributes.SetUnknown(&MF_MEDIA_ENGINE_CALLBACK, &notify)?;
            attributes.SetUnknown(&MF_MEDIA_ENGINE_DXGI_MANAGER, &manager)?;
            attributes.SetUINT32(&MF_MEDIA_ENGINE_VIDEO_OUTPUT_FORMAT, DXGI_FORMAT_B8G8R8A8_UNORM.0 as u32)?;
        }
        let factory: IMFMediaEngineClassFactory = unsafe { CoCreateInstance(&CLSID_MFMediaEngineClassFactory, None, CLSCTX_INPROC_SERVER)? };
        let engine = unsafe { factory.CreateInstance(0, &attributes)? };
        let engine_ex: IMFMediaEngineEx = engine.cast()?;
        if silent {
            unsafe { engine.SetMuted(true)? };
        }

        let orientation = mp4::inspect(source.as_ref());
        let stream: IStream = ReadStream { source, position: Mutex::new(0), hidden_matrices: orientation.matrices }.into();
        let byte_stream: IMFByteStream = unsafe { MFCreateMFByteStreamOnStream(&stream)? };
        let extension = name.rsplit('.').next().filter(|e| e.len() <= 5 && !e.is_empty()).unwrap_or("mp4").to_ascii_lowercase();
        let content_type = match extension.as_str() {
            "mov" => "video/quicktime",
            "3gp" | "3gpp" => "video/3gpp",
            "mkv" => "video/x-matroska",
            "webm" => "video/webm",
            "avi" => "video/x-msvideo",
            _ => "video/mp4",
        };
        unsafe {
            if let Ok(attrs) = byte_stream.cast::<IMFAttributes>() {
                let _ = attrs.SetString(&MF_BYTESTREAM_CONTENT_TYPE, &windows::core::HSTRING::from(content_type));
            }
            engine.SetAutoPlay(true)?;
            engine_ex.SetSourceFromByteStream(&byte_stream, &BSTR::from(format!("video.{extension}")))?;
        }
        Ok(Self { engine, device, context, frames: None, shared, volume: 1.0, rotation: orientation.rotation, failed, _manager: manager, _stream: stream })
    }

    /// The newest decoded frame, if there is one since the last call.
    pub fn poll_frame(&mut self) -> Option<ColorImage> {
        {
            let state = self.shared.inner.lock().ok()?;
            if state.error.is_some() || !state.ready {
                return None;
            }
        }
        let mut stamp = 0i64;
        // The wrapper maps S_FALSE ("no new frame") to success, so the raw call tells them apart.
        let result = unsafe { (Interface::vtable(&self.engine).OnVideoStreamTick)(Interface::as_raw(&self.engine), &mut stamp) };
        let fresh = result == S_OK;
        let pending = self.shared.inner.lock().ok().is_some_and(|mut state| std::mem::take(&mut state.frame_pending));
        if result.is_err() && result != S_FALSE {
            return None;
        }
        if !fresh && !pending {
            return None;
        }
        self.grab_frame()
    }

    fn grab_frame(&mut self) -> Option<ColorImage> {
        let (mut width, mut height) = (0u32, 0u32);
        unsafe { self.engine.GetNativeVideoSize(Some(&mut width), Some(&mut height)).ok()? };
        if width == 0 || height == 0 {
            return None;
        }
        let scale = (f64::from(MAX_FRAME_SIDE) / f64::from(width.max(height))).min(1.0);
        let (out_w, out_h) = (((f64::from(width) * scale) as u32).max(2) & !1, ((f64::from(height) * scale) as u32).max(2) & !1);
        if self.frames.as_ref().is_none_or(|f| f.width != out_w || f.height != out_h) {
            self.frames = Some(create_frames(&self.device, out_w, out_h).ok()?);
        }
        let frames = self.frames.as_ref()?;
        let target: IUnknown = frames.render.cast().ok()?;
        let area = RECT { left: 0, top: 0, right: out_w as i32, bottom: out_h as i32 };
        unsafe {
            self.engine.TransferVideoFrame(&target, None, &area, None).ok()?;
            self.context.CopyResource(&frames.staging, &frames.render);
            let mut mapped = D3D11_MAPPED_SUBRESOURCE::default();
            self.context.Map(&frames.staging, 0, D3D11_MAP_READ, 0, Some(&mut mapped)).ok()?;
            let pitch = mapped.RowPitch as usize;
            let source = std::slice::from_raw_parts(mapped.pData.cast::<u8>(), pitch * out_h as usize);
            let mut pixels = Vec::with_capacity(out_w as usize * out_h as usize);
            for row in source.chunks_exact(pitch).take(out_h as usize) {
                let (bgra, _) = row[..out_w as usize * 4].as_chunks::<4>();
                for px in bgra {
                    pixels.push(egui::Color32::from_rgb(px[2], px[1], px[0]));
                }
            }
            self.context.Unmap(&frames.staging, 0);
            let (pixels, shown_w, shown_h) = mp4::rotate(pixels, out_w as usize, out_h as usize, self.rotation);
            Some(ColorImage::new([shown_w, shown_h], pixels))
        }
    }

    /// Current state.
    pub fn state(&self) -> PlayState {
        if let Ok(state) = self.shared.inner.lock() {
            if let Some(error) = &state.error {
                return PlayState::Failed(error.clone());
            }
            if !state.ready {
                return PlayState::Loading;
            }
        }
        unsafe {
            if self.engine.IsEnded().as_bool() {
                PlayState::Ended
            } else if self.engine.IsPaused().as_bool() {
                PlayState::Paused
            } else {
                PlayState::Playing
            }
        }
    }

    /// Length in seconds.
    pub fn duration(&self) -> f64 {
        let value = unsafe { self.engine.GetDuration() };
        if value.is_finite() && value > 0.0 { value } else { 0.0 }
    }

    /// Position in seconds.
    pub fn position(&self) -> f64 {
        let value = unsafe { self.engine.GetCurrentTime() };
        if value.is_finite() && value > 0.0 { value } else { 0.0 }
    }

    /// Starts or resumes.
    pub fn play(&mut self) {
        let _ = unsafe { self.engine.Play() };
    }

    /// Pauses.
    pub fn pause(&mut self) {
        let _ = unsafe { self.engine.Pause() };
    }

    /// Jumps to `seconds`.
    pub fn seek(&mut self, seconds: f64) {
        let _ = unsafe { self.engine.SetCurrentTime(seconds.max(0.0)) };
    }

    /// Sets volume 0..=1.
    pub fn set_volume(&mut self, volume: f32) {
        self.volume = volume.clamp(0.0, 1.0);
        let _ = unsafe { self.engine.SetVolume(f64::from(self.volume)) };
    }

    /// Current volume.
    pub fn volume(&self) -> f32 {
        self.volume
    }
}

impl Drop for VideoPlayer {
    fn drop(&mut self) {
        // Stops playback and releases the byte stream before the reader goes away.
        let _ = unsafe { self.engine.Shutdown() };
    }
}

// ---------------------------------------------------------------------------------------------
// A still picture from a video, for gallery cards the phone made no preview for.
// ---------------------------------------------------------------------------------------------

/// Why no picture could be taken from a video.
#[derive(Debug)]
pub enum FrameError {
    /// Windows cannot decode this video (a codec it lacks, a damaged file); asking again won't help.
    Unsupported(String),
    /// The file could not be read, or took too long; worth another try.
    Unreadable(String),
}

/// A picture from a video and how long the video is.
pub struct FirstFrame {
    /// The picture, upright.
    pub image: ColorImage,
    /// Length of the video in seconds (0 when the file does not say).
    pub duration_secs: f64,
}

struct FrameJob {
    source: Arc<dyn RandomRead>,
    name: String,
    reply: mpsc::Sender<Result<FirstFrame, FrameError>>,
}

/// Longest wait for the first picture of one video.
const FRAME_TIMEOUT: Duration = Duration::from_secs(40);
/// Videos looked at at once; each one runs a media engine and a decoder.
const FRAME_WORKERS: usize = 2;

fn frame_workers() -> &'static Mutex<mpsc::Sender<FrameJob>> {
    static WORKERS: OnceLock<Mutex<mpsc::Sender<FrameJob>>> = OnceLock::new();
    WORKERS.get_or_init(|| {
        let (tx, rx) = mpsc::channel::<FrameJob>();
        let rx = Arc::new(Mutex::new(rx));
        for number in 0..FRAME_WORKERS {
            let rx = Arc::clone(&rx);
            let spawned = std::thread::Builder::new().name(format!("video-frames-{number}")).spawn(move || {
                loop {
                    let job = match rx.lock() {
                        Ok(guard) => guard.recv(),
                        Err(_) => break,
                    };
                    let Ok(job) = job else { break };
                    let result = first_frame_now(job.source, &job.name);
                    let _ = job.reply.send(result);
                }
            });
            if let Err(error) = spawned {
                log::warn!("could not start a video thumbnail thread: {error}");
            }
        }
        Mutex::new(tx)
    })
}

/// A picture from near the start of a video, with no sound and no window. Blocks the caller until
/// it has one (or fails); at most two videos are worked on at a time, the rest wait their turn.
pub fn first_frame(source: Arc<dyn RandomRead>, name: &str) -> Result<ColorImage, FrameError> {
    first_frame_info(source, name).map(|frame| frame.image)
}

/// Like [`first_frame`], and says how long the video is.
pub fn first_frame_info(source: Arc<dyn RandomRead>, name: &str) -> Result<FirstFrame, FrameError> {
    let (reply, answer) = mpsc::channel();
    let sender = frame_workers().lock().map_err(|_| FrameError::Unreadable("the video thread stopped".into()))?.clone();
    sender
        .send(FrameJob { source, name: name.to_owned(), reply })
        .map_err(|_| FrameError::Unreadable("the video thread stopped".into()))?;
    answer.recv().map_err(|_| FrameError::Unreadable("the video thread stopped".into()))?
}

fn first_frame_now(source: Arc<dyn RandomRead>, name: &str) -> Result<FirstFrame, FrameError> {
    let mut player = VideoPlayer::probe(source, name).map_err(FrameError::Unsupported)?;
    let started = Instant::now();
    let failure = |player: &VideoPlayer, message: String| {
        if player.read_failed() { FrameError::Unreadable(message) } else { FrameError::Unsupported(message) }
    };
    // The first picture the engine has.
    let first = loop {
        if let PlayState::Failed(message) = player.state() {
            return Err(failure(&player, message));
        }
        if let Some(frame) = player.poll_frame() {
            break frame;
        }
        if started.elapsed() > FRAME_TIMEOUT {
            return Err(FrameError::Unreadable("the video took too long to open".into()));
        }
        std::thread::sleep(Duration::from_millis(25));
    };
    let duration_secs = player.duration();
    // A second in, so a fade-in from black does not become the thumbnail. If that does not work
    // out in time the first picture will do.
    if duration_secs >= 3.0 {
        player.pause();
        let _ = player.poll_frame();
        player.seek(1.0);
        let seeking = Instant::now();
        while seeking.elapsed() < Duration::from_secs(10) {
            if let Some(image) = player.poll_frame() {
                return Ok(FirstFrame { image, duration_secs });
            }
            if matches!(player.state(), PlayState::Failed(_)) {
                break;
            }
            std::thread::sleep(Duration::from_millis(25));
        }
    }
    Ok(FirstFrame { image: first, duration_secs })
}

/// A file on this PC, readable at any offset from any thread.
pub struct LocalFile {
    file: std::fs::File,
    len: u64,
}

impl LocalFile {
    /// Opens `path` for reading.
    pub fn open(path: &std::path::Path) -> std::io::Result<Self> {
        let file = std::fs::File::open(path)?;
        let len = file.metadata()?.len();
        Ok(Self { file, len })
    }
}

impl RandomRead for LocalFile {
    fn len(&self) -> u64 {
        self.len
    }

    fn read_some(&self, offset: u64, buf: &mut [u8]) -> std::io::Result<usize> {
        use std::os::windows::fs::FileExt;
        self.file.seek_read(buf, offset)
    }
}
