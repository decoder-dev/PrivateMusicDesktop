//! Imported audio must survive a temporarily missing output without a VK session.
use pm_engine::audio::{SimulatedSink, Sink};
use pm_engine::controller::{Controller, RecoveryPolicy, Status, UiEvent};
use pm_engine::offline::OfflineStore;
use pm_engine::vk::VkClient;
use pm_engine::Error;
use std::sync::{atomic::{AtomicUsize, Ordering}, mpsc, Arc};
use std::time::{Duration, Instant};

#[test]
fn signed_out_local_play_reopens_a_missing_device_without_losing_the_song() {
    let dir = tempfile::tempdir().unwrap();
    // The checked-in fixture is a 0.2-second generated calibration tone.
    let path = dir.path().join("tone.wav");
    std::fs::write(&path, include_bytes!("fixtures/local-audio/sample.wav")).unwrap();
    let library = Arc::new(OfflineStore::open(dir.path().join("library")).unwrap());
    let saved = library.import_local(pm_engine::local_audio::inspect(&path, "tone.wav").unwrap()).unwrap();
    let opens = Arc::new(AtomicUsize::new(0));
    let count = opens.clone();
    let (tx, rx) = mpsc::channel();
    let controller = Controller::new(
        VkClient::with_base("http://127.0.0.1:9").unwrap(),
        move || {
            if count.fetch_add(1, Ordering::SeqCst) == 0 { return Err(Error::Stream("no audio output device".into())); }
            Ok(Box::new(SimulatedSink::new(48_000, 1, 0.05)) as Box<dyn Sink>)
        },
        move |e| { let _ = tx.send(e); },
        1.0,
    );
    controller.set_recovery_policy(RecoveryPolicy { time_scale: 0.01, ..Default::default() });
    controller.set_offline(library);
    controller.play_tracks(vec![saved.track.clone()], 0);
    let deadline = Instant::now() + Duration::from_secs(8);
    loop {
        match rx.recv_timeout(deadline.saturating_duration_since(Instant::now())).unwrap() {
            UiEvent::State(s) if s.status == Status::Playing => {
                assert_eq!(s.track.unwrap().id(), saved.track.id());
                assert_eq!(opens.load(Ordering::SeqCst), 2);
                return;
            }
            UiEvent::Error { kind, message } => panic!("file is intact; retry the audio device, not the song: {kind}: {message}"),
            UiEvent::SessionExpired => panic!("offline playback must not request a VK login"),
            _ => {}
        }
    }
}
