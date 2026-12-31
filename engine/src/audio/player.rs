//! Воспроизведение с раздельными потоками декодирования и вывода звука.
//!
//! Поток декодера ждёт данные, декодирует их, преобразует в формат устройства
//! и передаёт готовые блоки через ограниченный канал. Ожидание сети не блокирует
//! поток управления аудио.
//!
//! Аудиопоток (`run`) владеет выходным устройством, подаёт готовые блоки,
//! применяет паузу, громкость, перемотку и сообщает события. Сетевые запросы
//! и декодирование выполняются отдельно.

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::{self, Receiver as StdReceiver, RecvTimeoutError, Sender as StdSender};
use std::sync::Arc;
use std::thread::JoinHandle;
use std::time::{Duration, Instant};

use crossbeam_channel::{bounded, unbounded, Receiver, SendTimeoutError, Sender, TryRecvError};

use super::convert::Converter;
use super::sink::Sink;
use super::processing::{Processor as Equalizer, AudioSettings};
use super::spectrum::{Analyzer, Tap, BANDS};
use crate::stream::{spawn_fetch, Decoder, FetchConfig, SharedBuffer};
use crate::Error;

#[derive(Debug, Clone, PartialEq)]
pub enum PlayerEvent {
    /// Аудиовыход пересёк границу заранее подготовленного трека.
    Transition { from:String, to:String },
    /// Трек был запрошен; звук не запустился.
    Loading { track_id: String },
    /// Звук выходит из динамиков (или возобновляется).
    Playing { track_id: String },
    Paused { track_id: String },
    /// Поток прервался в середине дорожки, и воспроизведение ожидает данных.
    Buffering { track_id: String, on: bool },
    Position { track_id: String, seconds: f64, duration: f64 },
    /// Уровни (0…1) того, что играет прямо сейчас; только при включенном визуализаторе.
    Spectrum { bands: [f32; BANDS] },
    /// Трек доигрался сам по себе.
    Ended { track_id: String },
    Stopped,
    /// A controller seek overtook the final callback of a retired decoder.
    SeekUnavailable { track_id: String },
    Failed { track_id: String, error: Error },
}

#[derive(Debug)]
pub enum Command {
    TrackBuffer {track_id:String,reply:StdSender<Option<SharedBuffer>>},
    Prepare {track_id:String,url:String,duration:f64,fetch:FetchConfig},
    ClearPrepared,
    SetTransitions {gapless:bool,crossfade:f64},
    SetNormalization(bool),
    SetAnalysisDirectory(Option<std::path::PathBuf>),
    Play { track_id: String, url: String, duration: f64, start: f64, fetch: FetchConfig },
    /// Controller-assigned scope suppresses events from previous play/seek requests, including
    /// duplicate track IDs, after user intent has changed.
    ScopedPlay { scope: u64, track_id: String, url: String, duration: f64, start: f64, fetch: FetchConfig },
    ScopedSeek { scope: u64, track_id: String, seconds: f64 },
    Pause,
    Resume,
    Seek(f64),
    SetVolume(f32),
    /// Включает или выключает спектральный анализ (и его события).
    SetVisualizer(bool),
    /// Усиление эквалайзера в dB для `eq::BANDS`; `None` (или все нули) отключает его.
    SetEqualizer(Option<[f32; 10]>),
    SetAudioProcessing(AudioSettings),
    /// Закрывает звуковую карту, чтобы при следующем воспроизведении она открывалась снова
    /// (пользователь выбрал другой выход). Что бы ни играло, останавливается.
    ReopenSink,
    Stop,
    Shutdown,
}

enum Chunk {
    Audio { generation: u64, samples: Vec<f32> },
    End { generation: u64 },
    Failed { generation: u64, error: Error },
}

enum DecoderCommand {
    /// `near_end`: цель находится в пределах последних секунд длины VK, которая округляется в большую
    /// сторону и может находиться за пределами реального конца аудио.
    Seek { generation: u64, seconds: f64, near_end: bool },
}

/// Outgoing PCM is still audible until the device consumes `boundary_frame`.
/// The decoder may already be filling the sink with the incoming track.
struct PendingTransition {
    from: String,
    to: String,
    boundary_frame: u64,
    outgoing_base: f64,
    outgoing_duration: f64,
}

/// Все о воспроизводимом треке.
struct Session {
    tail:std::collections::VecDeque<f32>,
    track_id: String,
    source_url: String,
    output_format: (u32, usize),
    duration: f64,
    buffer: SharedBuffer,
    stop: Arc<AtomicBool>,
    chunks: Receiver<Chunk>,
    decoder_commands: Sender<DecoderCommand>,
    generation: u64,
    /// Время потока кадра приемника 0.
    base_seconds: f64,
    /// Преобразованные образцы ждут своего места в раковине.
    pending: Vec<f32>,
    pending_offset: usize,
    ended: bool,
    /// Устанавливается, когда поток умер; сообщается один раз, затем сеанс прерывается.
    failure: Option<Error>,
    started: bool,
    buffering: bool,
    tap: Tap,
    _fetch: JoinHandle<()>,
    _decoder: JoinHandle<()>,
}

#[derive(Clone)]
struct DecodeConfig{rate:u32,channels:usize,visualizer:bool,normalization:bool,analysis_dir:Option<std::path::PathBuf>}

impl Session {
    fn cancel(&self) {
        self.stop.store(true, Ordering::Relaxed);
        self.buffer.cancel();
    }
}

impl Drop for Session {
    fn drop(&mut self) {
        self.cancel();
    }
}

pub struct PlayerHandle {
    commands: StdSender<Command>,
    thread: Option<JoinHandle<()>>,
}

/// Клонируемый способ общения с потоком игрока (из его собственного обратного вызова событий, из
/// рабочих потоков). Он не является владельцем потока.
#[derive(Clone)]
pub struct Remote {
    commands: StdSender<Command>,
}

impl Remote {
    pub fn send(&self, command: Command) {
        let _ = self.commands.send(command);
    }

    pub fn track_buffer(&self,track_id:&str)->Option<SharedBuffer> {
        let (reply,receive)=mpsc::channel();
        self.send(Command::TrackBuffer{track_id:track_id.into(),reply});
        receive.recv_timeout(Duration::from_secs(2)).ok().flatten()
    }

    pub fn play(&self, track_id: &str, url: &str, duration: f64, start: f64, fetch: FetchConfig) {
        self.send(Command::Play { track_id: track_id.to_string(), url: url.to_string(), duration, start, fetch });
    }

    pub(crate) fn play_scoped(&self, scope: u64, track_id: &str, url: &str, duration: f64, start: f64, fetch: FetchConfig) {
        self.send(Command::ScopedPlay { scope, track_id: track_id.to_string(), url: url.to_string(), duration, start, fetch });
    }
    pub(crate) fn seek_scoped(&self, scope: u64, track_id: String, seconds: f64) {
        self.send(Command::ScopedSeek { scope, track_id, seconds });
    }

    pub fn pause(&self) { self.send(Command::Pause); }
    pub fn resume(&self) { self.send(Command::Resume); }
    pub fn seek(&self, seconds: f64) { self.send(Command::Seek(seconds)); }
    pub fn set_volume(&self, volume: f32) { self.send(Command::SetVolume(volume)); }
    pub fn set_visualizer(&self, on: bool) { self.send(Command::SetVisualizer(on)); }
    pub fn set_equalizer(&self, gains: Option<[f32; 10]>) { self.send(Command::SetEqualizer(gains)); }
    pub fn set_audio_processing(&self, settings: AudioSettings) { if settings.valid(){self.send(Command::SetAudioProcessing(settings));} }
    pub fn reopen_sink(&self) { self.send(Command::ReopenSink); }
    pub fn stop(&self) { self.send(Command::Stop); }
}

impl PlayerHandle {
    /// `make_sink` выполняется в аудиопотоке лениво при первом воспроизведении, поэтому приложение
    /// запускается без звуковой карты, и поток никогда не пересекает потоки.
    pub fn spawn<F>(make_sink: F, events: impl Fn(PlayerEvent) + Send + 'static) -> Self
    where
        F: FnMut() -> crate::Result<Box<dyn Sink>> + Send + 'static,
    {
        Self::spawn_scoped(make_sink, move |_, event| events(event))
    }

    pub(crate) fn spawn_scoped<F>(make_sink: F, events: impl Fn(u64, PlayerEvent) + Send + 'static) -> Self
    where
        F: FnMut() -> crate::Result<Box<dyn Sink>> + Send + 'static,
    {
        let (commands, receiver) = mpsc::channel();
        let thread = std::thread::Builder::new()
            .name("pm-audio".into())
            .spawn(move || run(receiver, make_sink, events))
            .expect("spawn audio thread");
        Self { commands, thread: Some(thread) }
    }

    pub fn remote(&self) -> Remote {
        Remote { commands: self.commands.clone() }
    }

    pub fn send(&self, command: Command) {
        let _ = self.commands.send(command);
    }

    pub fn play(&self, track_id: &str, url: &str, duration: f64, start: f64, fetch: FetchConfig) {
        self.send(Command::Play { track_id: track_id.to_string(), url: url.to_string(), duration, start, fetch });
    }

    pub fn pause(&self) { self.send(Command::Pause); }
    pub fn resume(&self) { self.send(Command::Resume); }
    pub fn seek(&self, seconds: f64) { self.send(Command::Seek(seconds)); }
    pub fn set_volume(&self, volume: f32) { self.send(Command::SetVolume(volume)); }
    pub fn set_visualizer(&self, on: bool) { self.send(Command::SetVisualizer(on)); }
    pub fn set_equalizer(&self, gains: Option<[f32; 10]>) { self.send(Command::SetEqualizer(gains)); }
    pub fn set_audio_processing(&self, settings: AudioSettings) { if settings.valid(){self.send(Command::SetAudioProcessing(settings));} }
    pub fn reopen_sink(&self) { self.send(Command::ReopenSink); }
    pub fn stop(&self) { self.send(Command::Stop); }
}

impl Drop for PlayerHandle {
    fn drop(&mut self) {
        let _ = self.commands.send(Command::Shutdown);
        if let Some(thread) = self.thread.take() {
            let _ = thread.join();
        }
    }
}

const POSITION_INTERVAL: Duration = Duration::from_millis(250);
/// Поиск так близко к длине VK (округленной) может оказаться за пределами реального конца.
const NEAR_END_SECONDS: f64 = 2.0;
/// Около 30 кадров в секунду для визуализатора; на телефоне 20: каждый кадр проходит через мост к WebView, а
/// разница в плавности на маленьком экране почти незаметна, в отличие от расхода батареи.
#[cfg(not(target_os = "android"))]
const SPECTRUM_INTERVAL: Duration = Duration::from_millis(33);
#[cfg(target_os = "android")]
const SPECTRUM_INTERVAL: Duration = Duration::from_millis(50);
/// Наполните раковину, когда она вмещает меньше этого значения, до `HIGH_WATER`. Пакетное заполнение
/// позволяет каждому потоку спать на несколько сотен миллисекунд за раз вместо того, чтобы просыпаться
/// десятки раз в секунду, что предотвращает расход заряда батареи при воспроизведении трека.
const LOW_WATER_SECONDS: f64 = 0.2;
const HIGH_WATER_SECONDS: f64 = 0.45;
/// Декодированные фрагменты (около 23 мс каждый) декодер может запускать раньше приемника.
const CHUNK_QUEUE: usize = 24;

fn run<F>(commands: StdReceiver<Command>, mut make_sink: F, emit: impl Fn(u64, PlayerEvent))
where
    F: FnMut() -> crate::Result<Box<dyn Sink>>,
{
    let scope = std::cell::Cell::new(0);
    let events = |event| emit(scope.get(), event);
    let mut sink: Option<Box<dyn Sink>> = None;
    let mut session: Option<Session> = None;
    let mut prepared:Option<Session>=None;
    let mut transition: Option<PendingTransition> = None;
    let mut retired:Option<Session>=None;
    let mut gapless=true;
    let mut crossfade=0.0f64;
    let mut normalization=false;
    let mut analysis_dir=None;
    let mut paused = false;
    let mut volume = 1.0f32;
    let mut last_position = Instant::now();
    let mut visualizer = false;
    let mut analyzer: Option<Analyzer> = None;
    let mut last_spectrum = Instant::now();
    let mut audio_settings=AudioSettings::default();
    let mut eq_gains: Option<[f32; 10]> = None;
    let mut eq: Option<Equalizer> = None;
    let mut eq_for: Option<(u32, usize)> = None; // формат устройства, для которого были созданы фильтры

    loop {
        // Сначала команды, поэтому Pause/Stop никогда не откладывает работу звука.
        let timeout = match (session.as_ref(), sink.as_ref()) {
            (Some(active), Some(output)) if !paused => {
                let wake = wake_after(active, output.as_ref(), last_position);
                if visualizer {
                    wake.min(SPECTRUM_INTERVAL.saturating_sub(last_spectrum.elapsed()).max(Duration::from_millis(5)))
                } else {
                    wake
                }
            }
            (Some(_), _) => Duration::from_millis(250),
            _ => Duration::from_millis(500),
        };
        let mut next = match commands.recv_timeout(timeout) {
            Ok(command) => Some(command),
            Err(RecvTimeoutError::Timeout) => None,
            Err(RecvTimeoutError::Disconnected) => return,
        };
        while let Some(command) = next.take().or_else(|| commands.try_recv().ok()) {
            let command = match command {
                Command::ScopedPlay { scope: value, track_id, url, duration, start, fetch } => {
                    scope.set(value);
                    Command::Play { track_id, url, duration, start, fetch }
                }
                Command::ScopedSeek { scope: value, track_id, seconds } => {
                    scope.set(value);
                    let audible = transition.as_ref().map(|t| t.from.as_str())
                        .or_else(|| session.as_ref().map(|s| s.track_id.as_str()));
                    if audible != Some(track_id.as_str()) {
                        events(PlayerEvent::SeekUnavailable { track_id });
                        continue;
                    }
                    Command::Seek(seconds)
                }
                other => other,
            };
            match command {
                Command::ScopedPlay { .. } | Command::ScopedSeek { .. } => unreachable!(),
                Command::TrackBuffer{track_id,reply}=>{let _=reply.send(session.as_ref().filter(|active|active.track_id==track_id).map(|active|active.buffer.clone()));}
                Command::SetNormalization(on) => {
                    if normalization != on {
                        normalization=on;
                        prepared=None;
                        rollback_transition(&mut session, &mut retired, &mut transition, sink.as_deref_mut(), eq.as_mut(), visualizer);
                    }
                }
                Command::SetAnalysisDirectory(path)=>{analysis_dir=path;}
                Command::Prepare{track_id,url,duration,fetch}=>{
                    prepared=None;
                    // The controller will prepare again after the audible transition commits.
                    if transition.is_some() { continue; }
                    if let Some(output)=sink.as_ref(){
                        match start_session(track_id,&url,duration,0.0,fetch,DecodeConfig{rate:output.sample_rate(),channels:output.channels(),visualizer,normalization,analysis_dir:analysis_dir.clone()}){
                            Ok(next)=>prepared=Some(next),Err(error)=>log::debug!("preparation unavailable: {}",error.kind()),
                        }
                    }
                }
                Command::ClearPrepared => {
                    prepared=None;
                    rollback_transition(&mut session, &mut retired, &mut transition, sink.as_deref_mut(), eq.as_mut(), visualizer);
                }
                Command::SetTransitions{gapless:on,crossfade:seconds} => {
                    let seconds=if seconds.is_finite(){seconds.clamp(0.0,10.0)}else{0.0};
                    if !on && seconds == 0.0 {
                        rollback_transition(&mut session, &mut retired, &mut transition, sink.as_deref_mut(), eq.as_mut(), visualizer);
                    }
                    gapless=on;
                    crossfade=seconds;
                }
                Command::Shutdown => return,
                Command::SetVolume(v) => {
                    volume = if v.is_finite() { v.clamp(0.0, 1.0) } else { 1.0 };
                    if let Some(sink) = sink.as_mut() {
                        sink.set_volume(volume);
                    }
                }
                Command::SetAudioProcessing(settings) => {
                    audio_settings=settings;eq_for=None;
                }
                Command::SetEqualizer(gains) => {
                    eq_gains = gains;
                    eq_for = None; // восстановить ниже
                }
                Command::SetVisualizer(on) => {
                    visualizer = on;
                    if let Some(s) = session.as_mut() {
                        s.tap.enabled = on;
                        if let Some(output)=sink.as_ref(){s.tap.align(output.played_frames()+output.queued_frames() as u64);}else{s.tap.reset();}
                    }
                    if !on {
                        analyzer = None;
                    }
                }
                Command::ReopenSink => {
                    prepared=None;transition=None;retired=None;
                    session = None;
                    sink = None;
                    analyzer = None;
                    paused = false;
                    events(PlayerEvent::Stopped);
                }
                Command::Stop => {
                    prepared=None;transition=None;retired=None;
                    session = None;
                    if let Some(sink) = sink.as_mut() {
                        sink.flush();
                    }
                    paused = false;
                    events(PlayerEvent::Stopped);
                }
                Command::Pause => {
                    if let (Some(s), Some(sink)) = (session.as_ref(), sink.as_mut()) {
                        if !paused {
                            paused = true;
                            sink.set_paused(true);
                            log::info!("pause applied to audio output at {:.2} s", position_seconds(s, sink.as_ref()));
                            events(PlayerEvent::Paused { track_id: transition.as_ref().map(|t|t.from.clone()).unwrap_or_else(||s.track_id.clone()) });
                        }
                    }
                }
                Command::Resume => {
                    if let (Some(s), Some(sink)) = (session.as_mut(), sink.as_mut()) {
                        if paused {
                            paused = false;
                            sink.set_paused(false);
                            log::info!("resume applied to audio output at {:.2} s", position_seconds(s, sink.as_ref()));
                            if s.started && !s.buffering && sink.queued_frames() > 0 {
                                events(PlayerEvent::Playing { track_id: transition.as_ref().map(|t|t.from.clone()).unwrap_or_else(||s.track_id.clone()) });
                            } else if s.started && !s.ended {
                                // pump() will clear this on the first successful sink write or EOF.
                                s.buffering = true;
                                events(PlayerEvent::Buffering { track_id: transition.as_ref().map(|t|t.from.clone()).unwrap_or_else(||s.track_id.clone()), on: true });
                            }
                        }
                    }
                }
                Command::Seek(seconds) => {
                    if transition.is_some() {
                        session = retired.take();
                        prepared = None;
                    }
                    transition = None;
                    if let (Some(s), Some(sink)) = (session.as_mut(), sink.as_mut()) {
                        seek(s, sink.as_mut(), seconds);
                        s.tap.enabled=visualizer;
                        if let Some(eq) = eq.as_mut() { eq.reset(); }
                        s.tap.reset();
                        events(position_event(s, sink.as_ref()));
                        last_position = Instant::now();
                    }
                }
                Command::Play { track_id, url, duration, start, fetch } => {
                    transition=None;retired=None;
                    session = None;
                    if let Some(eq) = eq.as_mut() { eq.reset(); }
                    // Здесь повторяется попытка устройства, которое исчезло (или никогда не
                    // открывалось).
                    if sink.as_ref().map(|s| !s.is_healthy()).unwrap_or(true) {
                        // Prepared PCM belongs to the old output/sample format and must not survive it.
                        prepared = None;
                        analyzer = None;
                        sink = None;
                        match make_sink() {
                            Ok(mut opened) => {
                                opened.set_volume(volume);
                                sink = Some(opened);
                            }
                            Err(error) => {
                                events(PlayerEvent::Failed { track_id, error });
                                continue;
                            }
                        }
                    }
                    let sink = sink.as_mut().expect("opened above");
                    sink.flush();
                    if !sink.is_healthy() {
                        prepared = None;
                        events(PlayerEvent::Failed { track_id, error: Error::Stream("audio output did not acknowledge a flush".into()) });
                        continue;
                    }
                    sink.set_paused(false);
                    paused = false;
                    let format = (sink.sample_rate(), sink.channels());
                    if eq_for != Some(format) {
                        eq = Equalizer::transition(eq.take(), eq_gains.as_ref(), format.0, format.1, audio_settings);
                        eq_for = Some(format);
                    }
                    events(PlayerEvent::Loading { track_id: track_id.clone() });
                    let reusable = prepared.take().filter(|next| {
                        next.track_id == track_id && next.source_url == url && next.output_format == format
                            && start == 0.0 && next.failure.is_none()
                    });
                    let started = if let Some(mut next) = reusable {
                        next.base_seconds = 0.0;
                        next.started = false;
                        next.tap.enabled = visualizer;
                        if let Some(eq) = eq.as_mut() {
                            eq.process(&mut next.pending);
                        }
                        Ok(next)
                    } else {
                        start_session(track_id.clone(), &url, duration, start, fetch, DecodeConfig { rate: sink.sample_rate(), channels: sink.channels(), visualizer, normalization, analysis_dir: analysis_dir.clone() })
                    };
                    match started {
                        Ok(started) => session = Some(started),
                        Err(error) => events(PlayerEvent::Failed { track_id, error }),
                    }
                }
            }
        }

        let (Some(active), Some(output)) = (session.as_mut(), sink.as_mut()) else { continue };
        if transition.as_ref().is_some_and(|t| output.played_frames() >= t.boundary_frame) {
            let committed = transition.take().expect("checked above");
            events(PlayerEvent::Transition { from: committed.from, to: committed.to });
            retired = None;
        }
        if let Some(next)=prepared.as_mut(){prefill(next,((crossfade+0.6)*f64::from(output.sample_rate())) as usize*output.channels());if next.failure.is_some(){prepared=None;}}
        if !output.is_healthy() {
            // Устройство вышло из строя: сообщите и позвольте приложению принять решение.
            let id = transition.take().map(|t|t.from).unwrap_or_else(||active.track_id.clone());
            retired=None;
            prepared=None;
            // Keep the controller's recovery position current even when callbacks stopped unexpectedly.
            if let Some(active) = session.as_ref().filter(|s| s.track_id == id) {
                events(position_event(active, output.as_ref()));
            }
            session = None;
            log::warn!("audio output is unresponsive; stopping the current stream for recovery");
            events(PlayerEvent::Failed { track_id: id, error: Error::Stream("audio device disconnected or stopped responding".into()) });
            continue;
        }

        let format = (output.sample_rate(), output.channels());
        if eq_for != Some(format) {
            eq = Equalizer::transition(eq.take(), eq_gains.as_ref(), format.0, format.1, audio_settings);
            eq_for = Some(format);
        }
        if !paused {
            let hold=prepared.as_ref()
                .filter(|next| transition.is_none() && !next.pending.is_empty())
                .map(|next|crossfade.min(active.duration*0.4).min(next.duration*0.4)).unwrap_or(0.0);
            pump(active, output.as_mut(), eq.as_mut(), hold, &events);
            if visualizer && active.started && last_spectrum.elapsed() >= SPECTRUM_INTERVAL {
                last_spectrum = Instant::now();
                let analyzer = analyzer.get_or_insert_with(|| Analyzer::new(output.sample_rate()));
                events(PlayerEvent::Spectrum { bands: analyzer.analyze(&active.tap, output.played_frames()) });
            }
        }
        if let Some(error) = active.failure.take() {
            let id = transition.take().map(|t|t.from).unwrap_or_else(||active.track_id.clone());
            retired=None;
            prepared=None;
            session = None;
            output.flush();
            events(PlayerEvent::Failed { track_id: id, error });
            continue;
        }

        // The next transition cannot retire the previous session until the output has crossed
        // its boundary and the controller has advanced the queue.
        if transition.is_none() && active.ended && active.pending_offset>=active.pending.len() && !paused {
            if (gapless || crossfade>0.0) && prepared.as_ref().is_some_and(|next|!next.pending.is_empty()) {
                let mut next=prepared.take().expect("checked above");
                let from=active.track_id.clone();let to=next.track_id.clone();
                let channels=output.channels();let rate=f64::from(output.sample_rate());
                let tail:Vec<f32>=active.tail.drain(..).collect();
                let fade=(tail.len().min(next.pending.len())/channels).min((crossfade.min(next.duration*0.4)*rate) as usize)*channels;
                let before=tail.len()-fade;
                let mut samples=tail[..before].to_vec();
                for i in 0..fade{let phase=(i/channels) as f32/(fade/channels).max(1) as f32*std::f32::consts::FRAC_PI_2;samples.push((tail[before+i]*phase.cos()+next.pending[i]*phase.sin()).clamp(-1.0,1.0));}
                samples.extend_from_slice(&next.pending[fade..]);
                if next.ended && crossfade>0.0{let keep=((crossfade.min(next.duration*0.4)*rate) as usize*channels).min(samples.len().saturating_sub(before+fade));let split=samples.len()-keep;next.tail.extend(samples.drain(split..));}
                let boundary=output.played_frames()+output.queued_frames() as u64+(before/channels) as u64;
                next.base_seconds= -(boundary as f64/rate);next.pending=samples;next.pending_offset=0;next.started=true;
                next.tap=std::mem::replace(&mut active.tap,Tap::new(false));next.tap.enabled=visualizer;
                if let Some(eq)=eq.as_mut(){eq.process(&mut next.pending);}
                transition = Some(PendingTransition {
                    from, to, boundary_frame: boundary,
                    outgoing_base: active.base_seconds, outgoing_duration: active.duration,
                });
                retired=session.take();
                session=Some(next);
                continue;
            }
            if !active.tail.is_empty(){active.pending=active.tail.drain(..).collect();active.pending_offset=0;if let Some(eq)=eq.as_mut(){eq.process(&mut active.pending);}continue;}
        }
        if transition.is_none() && !paused && active.ended && !active.buffering && output.queued_frames() == 0 && active.pending_offset >= active.pending.len() && active.tail.is_empty() {
            let id = active.track_id.clone();
            session = None;
            events(PlayerEvent::Ended { track_id: id });
            continue;
        }
        if !paused && last_position.elapsed() >= POSITION_INTERVAL {
            if let Some(t) = transition.as_ref() {
                let position = t.outgoing_base + output.played_frames() as f64 / f64::from(output.sample_rate());
                let seconds = if t.outgoing_duration > 0.0 { position.clamp(0.0, t.outgoing_duration) } else { position.max(0.0) };
                events(PlayerEvent::Position { track_id: t.from.clone(), seconds, duration: t.outgoing_duration });
            } else {
                events(position_event(active, output.as_ref()));
            }
            last_position = Instant::now();
        }
    }
}

/// Until the sink actually reaches the transition boundary, restoring the outgoing session is
/// possible. Queue edits, stopping crossfade, pause and sleep can invalidate the incoming track
/// even after its PCM was mixed. Flush that PCM and seek the retiring decoder to the audible
/// outgoing position instead of letting the cancelled track play.
fn rollback_transition(
    session: &mut Option<Session>,
    retired: &mut Option<Session>,
    transition: &mut Option<PendingTransition>,
    output: Option<&mut (dyn Sink + 'static)>,
    eq: Option<&mut Equalizer>,
    visualizer: bool,
) {
    if transition.take().is_none() {
        return;
    }
    *session = retired.take();
    if let (Some(active), Some(output)) = (session.as_mut(), output) {
        let seconds = position_seconds(active, output);
        seek(active, output, seconds);
        // Keep the user's existing pause state; the sink flush does not unpause the device.
        active.tap.enabled = visualizer;
        active.tap.reset();
        if let Some(eq) = eq { eq.reset(); }
    }
}

/// Подготовка следующего трека ограничена несколькими секундами PCM; декодер дальше ждёт канал.
fn prefill(session:&mut Session,limit:usize){
    while session.pending.len()<limit && !session.ended && session.failure.is_none(){
        match session.chunks.try_recv(){
            Ok(Chunk::Audio{generation,samples}) if generation==session.generation=>session.pending.extend(samples),
            Ok(Chunk::End{generation}) if generation==session.generation=>session.ended=true,
            Ok(Chunk::Failed{error,..})=>{session.failure=Some(error);session.cancel();},
            Ok(_)=>{},Err(TryRecvError::Empty)=>break,
            Err(TryRecvError::Disconnected)=>{session.failure=Some(Error::Stream("prepared decoder stopped".into()));break;},
        }
    }
}

fn position_seconds(session: &Session, sink: &dyn Sink) -> f64 {
    let played = sink.played_frames() as f64 / sink.sample_rate() as f64;
    let position = (session.base_seconds + played).max(0.0);
    if session.duration > 0.0 { position.min(session.duration) } else { position }
}

fn position_event(session: &Session, sink: &dyn Sink) -> PlayerEvent {
    PlayerEvent::Position {
        track_id: session.track_id.clone(),
        seconds: position_seconds(session, sink),
        duration: session.duration,
    }
}

/// Как долго аудиопоток может спать, прежде чем он снова начнет работать: до тех пор, пока сток не
/// опустеет до нижней отметки (или раньше, пока он ожидает декодера), и никогда не пройдет мимо
/// следующего отчета о местоположении.
fn wake_after(session: &Session, sink: &dyn Sink, last_position: Instant) -> Duration {
    let scale = sink.time_scale().max(1.0);
    let queued = sink.queued_frames() as f64 / sink.sample_rate() as f64;
    let until_refill = if session.pending_offset < session.pending.len() || queued < LOW_WATER_SECONDS {
        // Ожидается работа или устройство скоро разрядится.
        0.008
    } else {
        (queued - LOW_WATER_SECONDS) / scale
    };
    let until_report = POSITION_INTERVAL.saturating_sub(last_position.elapsed()).as_secs_f64();
    let end_check = if session.ended { 0.05 } else { f64::INFINITY };
    Duration::from_secs_f64(until_refill.min(until_report).min(end_check).clamp(0.005, 0.25))
}

/// Перемещает фрагменты из потока декодера в приемник.
fn pump(session: &mut Session, sink: &mut dyn Sink, mut eq: Option<&mut Equalizer>, hold_seconds:f64, events: &impl Fn(PlayerEvent)) {
    let hold=(hold_seconds*f64::from(sink.sample_rate())) as usize*sink.channels();
    loop {
        // Сначала закончите то, что осталось от предыдущего куска.
        if session.pending_offset < session.pending.len() {
            let room = sink.writable() / sink.channels() * sink.channels();
            if room == 0 {
                return;
            }
            let end = (session.pending_offset + room).min(session.pending.len());
            let written = sink.write(&session.pending[session.pending_offset..end]);
            session.tap.push(&session.pending[session.pending_offset..session.pending_offset + written], sink.channels());
            session.pending_offset += written;
            if written == 0 { return; }
            if session.buffering {
                session.buffering = false;
                events(PlayerEvent::Buffering { track_id: session.track_id.clone(), on: false });
            }
            if !session.started {
                session.started = true;
                events(PlayerEvent::Playing { track_id: session.track_id.clone() });
            }
            if session.pending_offset < session.pending.len() {
                return;
            }
            session.pending.clear();
            session.pending_offset = 0;
        }
        // Не ставьте в очередь больше верхней отметки: поиск должен смыть немного.
        if sink.queued_frames() as f64 / sink.sample_rate() as f64 > HIGH_WATER_SECONDS {
            return;
        }
        // Releasing a prepared next track can shorten the hold even while the decoder is idle.
        // Do not starve the device with playable outgoing samples still in the tail.
        let count = session.tail.len().saturating_sub(hold);
        if count > 0 {
            session.pending = session.tail.drain(..count).collect();
            session.pending_offset = 0;
            if let Some(eq) = eq.as_deref_mut() { eq.process(&mut session.pending); }
            continue;
        }
        match session.chunks.try_recv() {
            Ok(Chunk::Audio { generation, samples }) if generation == session.generation => {
                session.tail.extend(samples);
            }
            Ok(Chunk::End { generation }) if generation == session.generation => {
                session.ended = true;
                // Больше ничего не приходит, так что данных больше не ждем.
                if session.buffering {
                    session.buffering = false;
                    events(PlayerEvent::Buffering { track_id: session.track_id.clone(), on: false });
                }
            }
            Ok(Chunk::Failed { generation, error }) if generation == session.generation => {
                session.failure = Some(error);
                session.cancel();
                return;
            }
            Ok(_) => {} // устаревший фрагмент перед поиском
            Err(TryRecvError::Empty) => {
                // Ничего не декодировано и сток почти сухой: буферизация.
                if !session.ended && session.started && !session.buffering && sink.queued_frames() == 0 {
                    session.buffering = true;
                    events(PlayerEvent::Buffering { track_id: session.track_id.clone(), on: true });
                }
                return;
            }
            Err(TryRecvError::Disconnected) => {
                // Нить декодера исчезла. После End это нормально; в любой другой раз он умер, что не
                // должно выглядеть как законченный трек.
                if !session.ended {
                    session.failure = Some(Error::Stream("the decoder stopped unexpectedly".into()));
                    session.cancel();
                }
                return;
            }
        }
    }
}

fn seek(session: &mut Session, sink: &mut dyn Sink, seconds: f64) {
    session.tail.clear();
    let mut target = if seconds.is_finite() { seconds.max(0.0) } else { 0.0 };
    if session.duration > 0.0 {
        target = target.min((session.duration - 0.05).max(0.0));
    }
    session.generation = session.generation.wrapping_add(1);
    session.ended = false;
    session.failure = None;
    // A seek flushes the sink. Emit a fresh Playing only after new-generation PCM is
    // actually accepted; an old Buffering UI must not persist for the rest of the track.
    session.started = false;
    session.buffering = false;
    session.pending.clear();
    session.pending_offset = 0;
    let near_end = session.duration > 0.0 && target >= session.duration - NEAR_END_SECONDS;
    if session.decoder_commands.send(DecoderCommand::Seek { generation: session.generation, seconds: target, near_end }).is_err() {
        session.failure = Some(Error::Stream("the decoder stopped before seek".into()));
    }
    sink.flush();
    session.base_seconds = target;
}

fn start_session(
    track_id: String,
    url: &str,
    duration: f64,
    start: f64,
    fetch: FetchConfig,
    config:DecodeConfig,
) -> crate::Result<Session> {
    let buffer = SharedBuffer::new(fetch.max_stream_bytes);
    let fetch_thread = spawn_fetch(url.to_string(), fetch, buffer.clone());
    let (chunk_sender, chunks) = bounded::<Chunk>(CHUNK_QUEUE);
    let (decoder_commands, command_receiver) = unbounded::<DecoderCommand>();
    let stop = Arc::new(AtomicBool::new(false));
    let duration = if duration.is_finite() { duration.max(0.0) } else { 0.0 };
    let start = if start.is_finite() { start.max(0.0) } else { 0.0 };
    let start = if duration > 0.0 { start.min((duration - 0.05).max(0.0)) } else { start };

    let decoder_thread = {
        let buffer_for_error = buffer.clone();
        let buffer = buffer.clone();
        let stop = stop.clone();
        let decode_config=config.clone();
        let id=track_id.clone();
        std::thread::Builder::new()
            .name("pm-decode".into())
            .spawn(move || decode_loop(buffer, stop, chunk_sender, command_receiver, start, (id,duration,decode_config)))
            .map_err(|e| {
                buffer_for_error.cancel();
                Error::Stream(e.to_string())
            })?
    };
    Ok(Session {
        tail:std::collections::VecDeque::new(),
        track_id,
        source_url: url.to_string(),
        output_format: (config.rate, config.channels),
        duration,
        buffer,
        stop,
        chunks,
        decoder_commands,
        generation: 0,
        base_seconds: start,
        pending: Vec::new(),
        pending_offset: 0,
        ended: false,
        failure: None,
        started: false,
        buffering: false,
        tap: Tap::new(config.visualizer),
        _fetch: fetch_thread,
        _decoder: decoder_thread,
    })
}

/// Отправляет фрагмент, блокируя до тех пор, пока не останется место. Он просыпается, когда аудиопоток
/// принимает кусок (без опроса), и прекращает работу, если сеанс тем временем отменяется.
fn send_chunk(sender: &Sender<Chunk>, stop: &AtomicBool, mut chunk: Chunk) -> bool {
    loop {
        if stop.load(Ordering::Relaxed) {
            return false;
        }
        match sender.send_timeout(chunk, Duration::from_millis(250)) {
            Ok(()) => return true,
            Err(SendTimeoutError::Timeout(back)) => chunk = back,
            Err(SendTimeoutError::Disconnected(_)) => return false,
        }
    }
}

fn decode_loop(
    buffer: SharedBuffer,
    stop: Arc<AtomicBool>,
    sender: Sender<Chunk>,
    commands: Receiver<DecoderCommand>,
    start: f64,
    (track_id,duration,config):(String,f64,DecodeConfig),
) {
    let (out_rate,out_channels)=(config.rate,config.channels);
    let path=config.analysis_dir.filter(|_|track_id.len()<=64&&track_id.chars().all(|c|c.is_ascii_digit()||c=='_'||c=='-')).map(|dir|dir.join(format!("{track_id}-{out_channels}.json")));
    let mut normalizer=config.normalization.then(||super::loudness::Normalizer::new(out_rate,out_channels,path,duration,start));
    let mut generation = 0u64;
    let opened = (|| {
        let kind = buffer.wait_for_kind()?;
        let mut decoder = Decoder::open(buffer.reader(), kind)?;
        let at_end = start > 0.05 && !decoder.seek_for_playback(start, duration > 0.0 && start >= duration - NEAR_END_SECONDS)?;
        if let Some(error) = buffer.failure() { return Err(error); }
        let converter = Converter::new(decoder.sample_rate, decoder.channels, out_rate, out_channels)?;
        Ok::<_, Error>((decoder, converter, at_end))
    })();
    let (mut decoder, mut converter, mut at_end) = match opened {
        Ok(pair) => pair,
        Err(Error::Cancelled) => return,
        Err(error) => {
            send_chunk(&sender, &stop, Chunk::Failed { generation, error:buffer.failure().unwrap_or(error) });
            return;
        }
    };

    let mut input_format = (decoder.sample_rate, decoder.channels);
    let mut decoded = Vec::new();
    let mut converted = Vec::new();
    if at_end && !send_chunk(&sender, &stop, Chunk::End { generation }) { return; }
    loop {
        if stop.load(Ordering::Relaxed) {
            return;
        }
        // Последний Seek побеждает; более старые заменяются.
        let mut seek = None;
        while let Ok(DecoderCommand::Seek { generation: g, seconds, near_end }) = commands.try_recv() {
            seek = Some((g, seconds, near_end));
        }
        // В конце потока нечего декодировать: спать до тех пор, пока не придет Seek (или сеанс не будет
        // прерван), без опроса.
        if at_end && seek.is_none() {
            match commands.recv_timeout(Duration::from_millis(250)) {
                Ok(DecoderCommand::Seek { generation: g, seconds, near_end }) => seek = Some((g, seconds, near_end)),
                Err(_) => continue,
            }
        }
        if let Some((g, seconds, near_end)) = seek {
            if let Some(normalizer)=normalizer.as_mut(){normalizer.seeked();}
            generation = g;
            at_end = false;
            converter.reset();
            match decoder.seek_for_playback(seconds, near_end) {
                Ok(true) => {}
                Ok(false) => {
                    // A rounded-up duration can put the scrubber past the actual last sample.
                    // Do not turn an interrupted or otherwise failed fetch into natural EOF.
                    if let Some(error) = buffer.failure() {
                        send_chunk(&sender, &stop, Chunk::Failed { generation, error });
                        return;
                    }
                    at_end = true;
                    if !send_chunk(&sender, &stop, Chunk::End { generation }) { return; }
                    continue;
                }
                Err(Error::Cancelled) => return,
                Err(error) => {
                    send_chunk(&sender, &stop, Chunk::Failed { generation, error: buffer.failure().unwrap_or(error) });
                    return;
                }
            }
        }
        if at_end {
            continue;
        }
        decoded.clear();
        match decoder.next_block(&mut decoded) {
            Ok(true) => {
                converted.clear();
                let format = (decoder.sample_rate, decoder.channels);
                if format != input_format {
                    // A decoder may report a changed format after a packet/reset. Do not feed
                    // frames at a new rate/channel count into the old converter.
                    if let Err(error) = converter.flush(&mut converted) {
                        send_chunk(&sender, &stop, Chunk::Failed { generation, error });
                        return;
                    }
                    match Converter::new(format.0, format.1, out_rate, out_channels) {
                        Ok(next) => { converter = next; input_format = format; }
                        Err(error) => {
                            send_chunk(&sender, &stop, Chunk::Failed { generation, error });
                            return;
                        }
                    }
                }
                if let Err(error) = converter.process(&decoded, &mut converted) {
                    send_chunk(&sender, &stop, Chunk::Failed { generation, error });
                    return;
                }
                if let Some(normalizer)=normalizer.as_mut(){normalizer.process(&mut converted);}
                if !converted.is_empty() && !send_chunk(&sender, &stop, Chunk::Audio { generation, samples: std::mem::take(&mut converted) }) {
                    return;
                }
            }
            Ok(false) => {
                if let Some(error) = buffer.failure() {
                    send_chunk(&sender, &stop, Chunk::Failed { generation, error });
                    return;
                }
                converted.clear();
                if let Err(error) = converter.flush(&mut converted) {
                    send_chunk(&sender, &stop, Chunk::Failed { generation, error });
                    return;
                }
                if !converted.is_empty() {
                    if let Some(normalizer) = normalizer.as_mut() {
                        normalizer.process(&mut converted);
                    }
                    if !send_chunk(&sender, &stop, Chunk::Audio { generation, samples: std::mem::take(&mut converted) }) {
                        return;
                    }
                }
                if let Some(normalizer) = normalizer.as_ref() {
                    normalizer.finish();
                }
                at_end = true;
                if !send_chunk(&sender, &stop, Chunk::End { generation }) {
                    return;
                }
            }
            Err(Error::Cancelled) => return,
            Err(error) => {
                send_chunk(&sender, &stop, Chunk::Failed { generation, error:buffer.failure().unwrap_or(error) });
                return;
            }
        }
    }
}

#[cfg(test)]
mod playback_regressions {
    use super::*;
    use crate::audio::SimulatedSink;

    // One second of generated mono PCM silence. No network, recordings, or codec tools.
    fn local_source() -> (tempfile::TempDir, FetchConfig) {
        let dir = tempfile::tempdir().unwrap();
        let data_len = 48_000u32 * 2;
        let mut bytes = Vec::new();
        bytes.extend(b"RIFF");
        bytes.extend((36 + data_len).to_le_bytes());
        bytes.extend(b"WAVEfmt ");
        bytes.extend(16u32.to_le_bytes());
        bytes.extend(1u16.to_le_bytes()); // PCM
        bytes.extend(1u16.to_le_bytes()); // mono
        bytes.extend(48_000u32.to_le_bytes());
        bytes.extend(96_000u32.to_le_bytes());
        bytes.extend(2u16.to_le_bytes());
        bytes.extend(16u16.to_le_bytes());
        bytes.extend(b"data");
        bytes.extend(data_len.to_le_bytes());
        bytes.resize(bytes.len() + data_len as usize, 0);
        std::fs::write(dir.path().join("silence.wav"), bytes).unwrap();
        let mut fetch = FetchConfig::new("local-test");
        fetch.offline_dir = Some(dir.path().to_path_buf());
        (dir, fetch)
    }

    fn wait(rx: &mpsc::Receiver<PlayerEvent>, until: impl Fn(&PlayerEvent) -> bool) {
        let deadline = Instant::now() + Duration::from_secs(8);
        loop {
            let event = rx.recv_timeout(deadline.saturating_duration_since(Instant::now())).unwrap();
            if until(&event) { return; }
            assert!(!matches!(event, PlayerEvent::Failed { .. }), "{event:?}");
        }
    }

    #[test]
    fn prepared_track_id_does_not_override_a_changed_source() {
        let (_dir, fetch) = local_source();
        let (tx, rx) = mpsc::channel();
        let player = PlayerHandle::spawn(
            || Ok(Box::new(SimulatedSink::new(48000, 1, 1.0))),
            move |e| { let _ = tx.send(e); },
        );
        player.play("current", "offline:silence.wav", 1.0, 0.0, fetch.clone());
        wait(&rx, |e| matches!(e, PlayerEvent::Playing { track_id } if track_id == "current"));
        player.pause();
        wait(&rx, |e| matches!(e, PlayerEvent::Paused { .. }));
        player.send(Command::Prepare { track_id: "same".into(), url: "offline:silence.wav".into(), duration: 1.0, fetch: fetch.clone() });
        player.play("same", "offline:absent.wav", 1.0, 0.0, fetch);
        wait(&rx, |e| matches!(e, PlayerEvent::Failed { track_id, .. } if track_id == "same"));
    }

    #[test]
    fn invalidating_a_mixed_transition_restores_the_outgoing_session_and_flushes_incoming_pcm() {
        let (_dir, fetch) = local_source();
        let config = DecodeConfig { rate: 48000, channels: 1, visualizer: false, normalization: false, analysis_dir: None };
        let open = |id: &str| start_session(id.into(), "offline:silence.wav", 1.0, 0.0, fetch.clone(), config.clone()).unwrap();
        let mut retiring = Some(open("out"));
        let mut active = Some(open("in"));
        let mut boundary = Some(PendingTransition {
            from: "out".into(), to: "in".into(), boundary_frame: 24000,
            outgoing_base: 0.0, outgoing_duration: 1.0,
        });
        let mut output = SimulatedSink::new(48000, 1, 1.0);
        output.set_paused(true);
        assert!(output.write(&[0.0; 128]) > 0);
        rollback_transition(&mut active, &mut retiring, &mut boundary, Some(&mut output), None, true);
        let outgoing = active.unwrap();
        assert_eq!(outgoing.track_id, "out");
        assert_eq!(outgoing.generation, 1, "rollback reseeks from the audible position");
        assert!(outgoing.tap.enabled);
        assert_eq!(output.queued_frames(), 0, "queued mixed samples must not play after cancellation");
        assert!(retiring.is_none() && boundary.is_none());
    }
}
