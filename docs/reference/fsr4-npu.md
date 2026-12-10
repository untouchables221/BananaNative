# FSR 4 on the Hexagon NPU: the upscaler and ML frame generation

AMD's FSR 4.1.1 upscaler and its ML frame generation, run on a Snapdragon's Hexagon NPU through Qualcomm's QNN. An opt-in build (`-PnxFsr4Npu=true`, `BuildConfig.NX_FSR4_NPU`) with the pack's assets; `DM_VK_DLSS=5` selects the upscaler, `DM_FG_ENGINE=fsr4` (or the launcher's Frame generation row) the frame generation.

## What it is

Two consumers of one pack:

| Part | Graphs | Runs | Switch |
|---|---|---|---|
| Upscaler | `v<arch>/nf4_k1h.bin`, `nf4up_k1h.bin` + `1080/<preset>/*.spv` | `vka_fsr4.c`, the DLSS op's mode 5 | `DM_VK_DLSS=5` |
| Frame generation | `v<arch>/mlfi_s1.bin`, `mlfi_s3.bin` | `vka_fsr4_fg.c`, from the upscaler's two snapshots | `DM_FG_ENGINE=fsr4`, `FgChoice.FSR4` |

Both go through `vka_fsr4_qnn.c`: a QNN backend (`libQnnHtp.so`), a context per graph, and the tensors in shared memory the GPU writes and the NPU reads.

## Requirements

- **The pack.** `jni/arm64-v8a/` (the QNN libraries and the V<arch> stubs, unpacked to the app's native lib dir), `1080/{performance,ultraperf}/` (the SPIR-V passes the GPU runs) and `v<arch>/` (the graphs), `adsp/` (the HTP's own libraries and cat files). `Fsr4Assets.prepare` copies them to `filesDir/fsr4` once per build tag and sets `DM_FSR4_DIR` and `ADSP_LIBRARY_PATH`; `-PnxFsr4AssetsDir` is where gradle takes them from.
- **The arch.** A pack is for one Hexagon arch (`-PnxFsr4HtpArch`, default 81). The host reads the device's and refuses a mismatch before it loads a graph (`htp_arch_ok` in `vka_fsr4_qnn.c`), so a pack copied to another phone fails with one line instead of a crash.
- **A QNN-capable driver.** `libQnnHtp.so` needs the vendor's HTP driver; on a phone whose vendor blocks it the session fails with `[RED]` lines from the backend.

## Coherency: the NPU's writes are not the GPU's reads

**Symptom:** the upscaled picture shows bands or blocks of the previous frame, or a stale strip at the bottom, on a device where the same pack is clean on another; it comes and goes with the preset and the frame size.

**Cause:** the shared buffers are dma-bufs the GPU writes and the NPU reads, and the NPU's output is read back by the GPU. Where the buffers are not hardware-coherent the CPU has to clean and invalidate the caches around each handover; a driver that reports its dma-bufs as coherent is trusted, and one that does not must be cleaned. The host asks `DMA_BUF_IOCTL` for the buffers' coherency, and cleans where the answer is "no" (`civac_range` in `vka_fsr4_qnn.c`).

**Fix:** `DM_VK_FSR4_CIVAC` (`auto` by default: clean when the buffer says it is not coherent, always with `1`, never with `0`). Logged once per session with the decision and the reason.

**Found on:** Fire Emblem: Fortune's Weave, [its note](../../dm/games/04007EF01F8AE000/README.md).

## The fd's lifetime

**Symptom:** a frame takes the previous frame's motion vectors, or the upscaler writes into a buffer the GPU already draws from, once in a while.

**Cause:** an AHB's dma-buf fd is only good while the image that owns it lives. A snapshot that keeps the fd but drops the image (or the reverse: the image dies while the graph still holds the fd) hands the NPU a number that now means another buffer.

**Fix:** the snapshot holds the image, not just the fd, until the graph's fence has signalled (`vka_fsr4_fg.c`'s pin: `vka_fgui_pin` / `vka_fgui_unpin`, and the same rule for the upscaler's own inputs).

## Frame generation

The upscaler op takes a depth and a motion-vector snapshot per frame (`vka_fgui.c`); the frame generator interpolates between two of them on the NPU and hands the result back as a generated image, at one generated frame a game frame. The launcher's third engine (`FgChoice.FSR4`) selects it; a build without `mlfi_s1.bin` and `mlfi_s3.bin` does not offer it (`Fsr4Assets.hasFrameGen`).

Found on the SM8850 (FEFW at 1920x1080): both graphs load and the chain reports `chain ready for 1920x1080 (2x ML interpolation)`; a generated frame costs S1 4.30 ms and S3 1.97 ms of HTP inside 9.9-10.7 ms of wall, with the game's motion vectors, its depth and its UI layer all in the call (`gamemv=1 ui=1 cut=1`). `DM_VK_FSR4_FG_DUMP=<n>` writes the next n frames as `fsr4fg-<frame>-{in0,in1,gen0,flow,w}.png` beside `DM_CTL`'s file, after the synthesis fence, so a dump is a finished frame: at frame 2013 the generated picture sits between its two inputs with the UI composited back on it and their sharpness. Two things had to be right for the call to be that complete. The snapshot keys (`vka_fgui.c` `keys_build`) were the motion-vector engine's, so this generator showed `gamemv=0 depth=0 ui=0` on a build where the DLSS op had already snapped a depth image: it counts as a reader of the same snapshots now. And the flag that says this engine is the chosen one goes up at its first frame, after the keys were built, so `vka_fsr4_fg_enable` moves the environment generation and the keys are built again. The UI layer's composite and the cut guard also need the header `fgui/spv.py` writes; without it the generator reads its inputs and LSFG reads the picture with UI, one `[RED]` line each. Against LSFG in the same area both engines turn 30 fps into 59-60 presented frames and the GPU busy p50 is 11.1 against 11.2 ms; what differs is where the generation sits: LSFG's draws are recorded with the game's frame (`recording start to GPU end` p50 23.1-24.3 ms, replay recording 20.8-21.8 ms a frame), while S1 and S3 run on the NPU outside that window (18.5 ms, 15.7 ms).

## Switches

| Switch | Meaning |
|---|---|
| `DM_VK_DLSS=5` | the upscaler (4 is FSR 3.1, 3 GSR2, 2 FSR 1, 1 bilinear) |
| `DM_FG_ENGINE=fsr4` | the frame generation engine (else the launcher's row) |
| `DM_VK_FSR4_LOG` | one line a session: the arch, the graphs, the session's status |
| `DM_VK_FSR4_CIVAC` | `auto`, `1`, `0`: the cache maintenance around each handover |
| `DM_VK_FSR4_FG_LOG`, `DM_VK_FSR4_FG_DUMP` | the frame generator's lines, and its output images dumped |
| `DM_VK_FSR4_FG_GAMEMV` | `0`: generate without the game's own motion vectors |

## Where the code is

`dm/gfx/vk_android/vka_fsr4.c` (the upscaler's passes and its place in the DLSS op), `vka_fsr4_qnn.c` and `.h` (the QNN backend, the sessions, the tensors), `vka_fsr4_fg.c` and `_spv.h` (the frame generator), `vka_fgui.c` (the snapshots), `android/host/CMakeLists.txt` (`NX_FSR4_NPU`), `android/app/src/main/java/dev/nxnative/android/Fsr4Assets.java` and `Lsfg.java` (the unpack, the row), `android/app/src/main/cpp/nxlaunch.c` (`frameGenEngine`).
