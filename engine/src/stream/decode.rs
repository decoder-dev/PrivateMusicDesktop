use symphonia::core::audio::SampleBuffer;
use symphonia::core::codecs::{Decoder as SymDecoder, DecoderOptions, CODEC_TYPE_NULL};
use symphonia::core::errors::Error as SymError;
use symphonia::core::formats::{FormatOptions, FormatReader, SeekMode, SeekTo};
use symphonia::core::io::{MediaSourceStream, MediaSourceStreamOptions};
use symphonia::core::meta::MetadataOptions;
use symphonia::core::probe::Hint;
use symphonia::core::units::Time;

use super::buffer::{BufferReader, ElementaryKind};
use crate::{Error, Result};

/// Декодирует элементарный поток в [`BufferReader`] в чередующийся f32.
pub struct Decoder {
    format: Box<dyn FormatReader>,
    decoder: Box<dyn SymDecoder>,
    track_id: u32,
    pub sample_rate: u32,
    pub channels: usize,
    /// Кадры, которые нужно выбросить после поиска, чтобы они попадали в точное время.
    skip_frames: u64,
    scratch: Option<SampleBuffer<f32>>,
}

fn stream_error(error: SymError) -> Error {
    match error {
        SymError::IoError(io) if super::buffer::is_cancelled_io(&io) => Error::Cancelled,
        SymError::IoError(io) => io.get_ref().and_then(|inner| inner.downcast_ref::<Error>()).cloned()
            .unwrap_or_else(|| Error::Stream(format!("decoder: {io}"))),
        other => Error::Stream(format!("decoder: {other}")),
    }
}

impl Decoder {
    /// Блокируется до тех пор, пока не будет загружено достаточное количество потока для его
    /// идентификации.
    pub fn open(reader: BufferReader, kind: ElementaryKind) -> Result<Self> {
        let mut hint = Hint::new();
        match kind {
            ElementaryKind::AdtsAac => { hint.with_extension("aac"); }
            ElementaryKind::Mp3 => { hint.with_extension("mp3"); }
            ElementaryKind::LocalFile => {}
        }
        let source = MediaSourceStream::new(Box::new(reader), MediaSourceStreamOptions::default());
        let probed = symphonia::default::get_probe()
            .format(&hint, source, &FormatOptions { enable_gapless: true, ..Default::default() }, &MetadataOptions::default())
            .map_err(stream_error)?;
        let format = probed.format;
        let track = format
            .tracks()
            .iter()
            .find(|t| t.codec_params.codec != CODEC_TYPE_NULL)
            .ok_or_else(|| Error::Stream("no audio track".into()))?;
        let track_id = track.id;
        let sample_rate = track.codec_params.sample_rate.ok_or_else(|| Error::Stream("unknown sample rate".into()))?;
        let channels = track.codec_params.channels.map(|c| c.count()).unwrap_or(2).max(1);
        let decoder = symphonia::default::get_codecs()
            .make(&track.codec_params, &DecoderOptions::default())
            .map_err(stream_error)?;
        Ok(Self { format, decoder, track_id, sample_rate, channels, skip_frames: 0, scratch: None })
    }

    /// Добавляет следующий блок чередующихся выборок к `out`. `Ok(false)` — конец потока.
    pub fn next_block(&mut self, out: &mut Vec<f32>) -> Result<bool> {
        loop {
            let packet = match self.format.next_packet() {
                Ok(packet) => packet,
                Err(SymError::IoError(io)) if io.kind() == std::io::ErrorKind::UnexpectedEof => return Ok(false),
                Err(SymError::ResetRequired) => {
                    self.decoder.reset();
                    continue;
                }
                Err(other) => return Err(stream_error(other)),
            };
            if packet.track_id() != self.track_id {
                continue;
            }
            match self.decoder.decode(&packet) {
                Ok(decoded) => {
                    let spec = *decoded.spec();
                    self.channels = spec.channels.count().max(1);
                    self.sample_rate = spec.rate;
                    let needed = decoded.capacity() as u64;
                    let scratch = match &mut self.scratch {
                        Some(buf) if buf.capacity() as u64 >= needed * spec.channels.count() as u64 => buf,
                        slot => slot.insert(SampleBuffer::<f32>::new(needed, spec)),
                    };
                    scratch.copy_interleaved_ref(decoded);
                    let mut samples = scratch.samples();
                    if self.skip_frames > 0 {
                        let drop_samples = ((self.skip_frames as usize) * self.channels).min(samples.len());
                        self.skip_frames -= (drop_samples / self.channels) as u64;
                        samples = &samples[drop_samples..];
                    }
                    if samples.is_empty() {
                        continue;
                    }
                    out.extend_from_slice(samples);
                    return Ok(true);
                }
                // Поврежденный кадр стоит кадра, а не дорожки.
                Err(SymError::DecodeError(reason)) => {
                    log::debug!("skipping undecodable frame: {reason}");
                }
                Err(SymError::IoError(io)) if io.kind() == std::io::ErrorKind::UnexpectedEof => return Ok(false),
                Err(other) => return Err(stream_error(other)),
            }
        }
    }

    /// Перемещает поток на `seconds`. Блокируется, пока загрузка продолжается.
    pub fn seek(&mut self, seconds: f64) -> Result<()> {
        self.seek_for_playback(seconds, false).map(|_| ())
    }

    /// False means the requested position is genuinely past the end of the stream, and only
    /// when the reported duration may have rounded up. Network/format failures remain errors.
    pub(crate) fn seek_for_playback(&mut self, seconds: f64, allow_eof: bool) -> Result<bool> {
        let seconds = if seconds.is_finite() { seconds.max(0.0) } else { 0.0 };
        let seeked = match self.format.seek(
            SeekMode::Accurate,
            SeekTo::Time { time: Time::from(seconds), track_id: Some(self.track_id) },
        ) {
            Ok(seeked) => seeked,
            Err(SymError::SeekError(symphonia::core::errors::SeekErrorKind::OutOfRange)) if allow_eof => return Ok(false),
            Err(SymError::IoError(io)) if allow_eof && io.kind() == std::io::ErrorKind::UnexpectedEof => return Ok(false),
            Err(error) => return Err(stream_error(error)),
        };
        self.decoder.reset();
        self.skip_frames = seeked.required_ts.saturating_sub(seeked.actual_ts);
        Ok(true)
    }
}
