---
date: 2026-12-19
status: DRAFT
---
# Research: Phone-Based Room Measurement and Automatic EQ

## 1. Motivating setup
- **Mackie Thump 15A** (15" powered PA speaker) driven from the master out of a **Roland TD-17KVX** drum module.
- The TD-17 also receives **Bluetooth audio** from a phone, so drums and music share one path: `TD-17 master out → Thump`.
- In a small room the low end booms at particular frequencies (room modes excited by the 15" woofer).
- Findings about this setup:
  - The Thump 15A appears to have no app control (only the Thump BST and v4 models have Thump Connect apps). Nothing found suggests any Thump app does automatic room correction.
  - A TD-17 master EQ wasn't confirmed in Roland's documentation. Per-instrument EQ exists. Related Roland modules (SPD-SX PRO) have a 4-band master EQ on the master out.
  - An EQ app on the phone only affects the phone's audio stream, not the drums. Correcting both needs an EQ between the TD-17 and the Thump.

## 2. How automatic room EQ works
1. **Excitation**
   - **Exponential sine sweep (ESS, Farina 2000).** Convolving the recording with the sweep's inverse filter gives the impulse response (IR). Harmonic distortion lands *before* the main IR, so it's easy to cut out. An unknown delay just shifts the IR peak, which makes ESS robust to Bluetooth delay.
   - **Pink noise with an analyzer (RTA) or two-channel FFT.** Doesn't depend on delay, and gives a continuous reading. Two-channel transfer function: `H = Sxy / Sxx`.
   - **Music as the test signal.** The same two-channel method, with music as the reference. Needs delay alignment (cross-correlation) and long averaging. This is the basis for "measure while playing".
2. **Measurement positions.** One spot gives a correction for that spot only. Average 3–8 positions across the listening area (power average of magnitudes), or use a moving-mic measurement.
3. **Windowing and smoothing.**
   - Frequency-dependent windowing, or fractional-octave smoothing (1/3–1/6 octave for EQ decisions, 1/48 for display).
   - Psychoacoustic smoothing (as in REW) weights peaks more than dips, because people hear peaks more.
4. **Target curve.** Flat, or a "house curve" with a gentle downward tilt (bass +3 to +6 dB below about 100 Hz, falling toward high frequencies). Listeners usually prefer a tilt to flat.
5. **Filter fitting.**
   - Parametric EQ (biquads, RBJ cookbook formulas) fitted by greedy peak-picking followed by a constrained least-squares fit (frequency, gain, Q per filter).
   - The alternative is FIR (minimum or mixed phase), which also corrects timing but needs convolution.
6. **Rules of thumb**
   - **Cut peaks, don't fill dips.** Dips caused by sound cancelling itself (reflections, modal nulls) don't respond to boosting and waste amplifier headroom.
   - **Correct mainly below the Schroeder frequency** (`f_s ≈ 2000·√(RT60/V)`, usually 150–300 Hz in a small room). Below it, individual room modes dominate and are equalizable at the listening area. Above it, the response depends on position and is better left alone.
   - Limit boosts (≤ +3 dB), lower overall level to leave headroom, and keep a high-pass filter at the speaker's lowest usable frequency.
7. **Room analysis**
   - RT60 from the IR's backward-integrated decay (Schroeder integration) per octave band.
   - Mode detection: narrow peaks below `f_s` with long decay (waterfall).
   - Axial modes: `f = n·c/2L`. They can be guessed from room dimensions if the user enters them.

## 3. Machine learning in this field
- Academic work exists (neural room equalization, learned mic compensation, preference-based target curves), but **no shipping consumer tool relies on ML for the main EQ**. DSP does the work.
- Where ML could plausibly help this project:
  - Estimating the frequency response of unknown phone mics.
  - Suggesting a target curve from the room, genre and user's preferences.
  - Measuring passively from music while it plays.
- None of these needs a GPU when running. A small TFLite or ONNX model on the phone would do; a GPU only helps with training.

## 4. Existing apps and tools

### Phone apps
| Tool | Platform | Measures | Fits filters | Applies EQ | Open source |
|---|---|---|---|---|---|
| HouseCurve | iOS | Yes (sweep, pink noise; built-in or external mic) | Yes (PEQ / FIR) | No (export only) | No |
| Room AutoEQ | iOS | Yes (20–200 Hz, subwoofer) | Yes | Unclear | No |
| Dirac Live | iOS / Android | Needs external mic and Dirac hardware | Yes | Only on Dirac-enabled receivers | No |
| Sonos Trueplay, HomePod | iOS / vendor | Yes | Yes | Only their own speakers | No |
| Wavelet | Android | No | Headphone AutoEQ database | Yes (system-wide, DynamicsProcessing) | No |
| RootlessJamesDSP | Android | No | Headphone AutoEQ | Yes (capture mode: PEQ, FIR convolver) | Yes (GPL-3.0) |

### Desktop and open source
- **REW (Room EQ Wizard).** Free, closed source. The de facto standard for measurement, averaging, an automatic EQ wizard and filter export.
- **Open Sound Meter.** Open source two-channel FFT analyzer.
- **DRC-FIR (Denis Sbragion).** Open source FIR room correction.
- **CamillaDSP.** Open source DSP engine (PEQ, FIR), runs on a Raspberry Pi. A good model for a separate DSP box.
- **Equalizer APO.** Open source system-wide EQ for Windows. Its filter text format is a common way to exchange EQ settings.
- **AutoEq (jaakkopasanen).** Open source headphone auto-EQ. Its PEQ optimizer is a useful reference for filter fitting.

### Hardware with automatic EQ
- **dbx DriveRack PA2.** AutoEQ wizard with a measurement mic, aimed at PA speakers.
- **Behringer DEQ2496.** Auto-EQ with a mic.
- **miniDSP 2x4 HD.** No auto-EQ of its own; loads filters made in REW.

### Gap
Nothing found that **measures the room + fits the EQ + applies it system-wide + works with any speaker** in one phone app. Android is the only mainstream platform that allows system-wide processing of other apps' audio.

## 5. Android platform notes
- `android.media.audiofx.DynamicsProcessing` (API 28+):
  - Per-channel pre-EQ, multi-band compressor, post-EQ and limiter.
  - EQ bands are defined by upper cutoff frequency and gain. Many bands (64–128) can approximate any smooth curve.
  - Can attach to session 0 (global; discouraged and not reliable on every phone) or to individual sessions players announce with `ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION`.
- `AudioPlaybackCapture` (API 29+):
  - Captures other apps' audio so our own engine can process it and play it back.
  - Needs MediaProjection consent. Apps can opt out of capture.
  - Muting the original stream needs tricks (RootlessJamesDSP uses Shizuku/ADB permissions).
- Measurement input:
  - Request `MediaRecorder.AudioSource.UNPROCESSED`, checking `AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED`; fall back to `VOICE_RECOGNITION`.
  - Oboe for low-latency, full-duplex audio.
  - USB audio-class mics (UMIK-1) work on Android 9+. Their calibration file is `.txt` (frequency, dB [, phase]).
- Output device detection: `AudioDeviceCallback` and `AudioManager.getDevices(GET_DEVICES_OUTPUTS)`. Bluetooth devices are identified by their address.

## 6. References
- Mackie Thump Connect: https://apps.apple.com/us/app/mackie-thump-connect/id1240941059
- Thump Connect 2 reference guide: https://mackie.com/img/file_resources/Thump_Connect_2_RG.pdf
- Thump15A listing: https://guitarcenter.com/Mackie/Thump15A-15-Powered-Loudspeaker-1500000052830.gc
- TD-17KVX2 owner's manual: https://www.adorama.com/col/productManuals/ROTD17KVX2SK.pdf
- Roland master EQ (SPD-SX PRO): https://static.roland.com/manuals/SPD-SX_PRO_reference_v200/en-US/557870603.html
- HouseCurve: https://apps.apple.com/us/app/housecurve/id1470695018
- Room AutoEQ: https://apps.apple.com/app/id6753734155
- Dirac Live: https://apps.apple.com/us/app/dirac-live/id1439901949
- Open source Android equalizer (F-Droid): https://f-droid.org/en/packages/com.bearinmind.equalizer314/
- Farina, A. "Simultaneous measurement of impulse response and distortion with a swept-sine technique", AES 108th Convention, 2000.
- RBJ Audio EQ Cookbook (R. Bristow-Johnson): biquad formulas.
