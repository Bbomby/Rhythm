# Visualizer: preset packs and scenes

Rhythm's visualizer runs MilkDrop presets on the GPU and can stack up to 12 layers. This page covers
two things:

- **Preset packs**: install extra MilkDrop presets from any web address that hosts a pack index.
- **Scenes**: save a layer setup for one song so it comes back every time that song plays.

Open the visualizer from the player: **⋯ → Visualizer**. Tap the screen to show the controls.

---

## Preset packs

Rhythm ships with a small set of original presets. Packs add more, and they are opt-in: nothing is
downloaded until you choose a pack.

### Install a pack

1. In the visualizer, tap **⚙ → Get more presets (packs)**.
2. Under **Preset packs**, type the address of a pack source and tap **Add**. Either form works:
   - the folder: `https://example.com/presets/`
   - the index file itself: `https://example.com/presets/index.json`
3. The source's packs are listed with their preset count, size and licence. Tap **Install** on one
   pack, or **Install all (N packs, M presets)** to get everything you don't have yet.
4. New presets show up straight away in the preset search and in auto-change.

To free space, tap **Remove** next to an installed pack. Removing a source keeps the packs you already
installed from it.

Every download is checked against the SHA-256 in the index. If the file on the server has changed or
the download is corrupted, the pack is not installed and you see *checksum mismatch*.

### Import presets without a source

You don't need a server for your own files:

- **⚙ → Import .milk / .zip** takes single presets or zip archives.
- **⚙ → Import folder** takes a whole folder, including subfolders.

### Host your own pack source

A source is a static folder containing `index.json` plus zip files. GitHub Pages, GitHub Releases,
any nginx or Apache server, or the machine that runs your Navidrome all work. Plain `http://` works
(Rhythm allows it for self-hosted servers), but use HTTPS for anything reachable from the internet.

Build one with `makepack.py` from the
[rhythm-viz-presets](../../rhythm-viz-presets) repo:

```bash
python tools/makepack.py --out site/ --source-name "My presets" \
    --pack originals:"Rhythm Originals":presets \
    --pack mine:"My collection":/path/to/milk/folder --chunk 2500
```

- `--pack id:name:folder` adds one pack. Repeat it for each pack.
- `--chunk N` splits big folders into packs of at most N presets, named by letter range (e.g. "A–C").
  2,500 presets is about 7–8 MB per zip.

Upload the whole `site/` folder and add its address in Rhythm.

#### `index.json` format (version 1)

```json
{
  "version": 1,
  "name": "My presets",
  "packs": [
    {
      "id": "mine-01",
      "name": "My collection A–C",
      "description": "2500 presets",
      "presets": 2500,
      "bytes": 8171114,
      "sha256": "<sha-256 of the zip, hex>",
      "url": "packs/mine-01.zip",
      "license": "personal use"
    }
  ]
}
```

| Field | Notes |
|---|---|
| `id` | Folder name on the phone. Letters, digits, `.`, `_` and `-` only; other characters become `_`. |
| `url` | Absolute, or relative to `index.json`. Redirects are followed. |
| `sha256` | Optional, but recommended. If it's missing, the download isn't verified. |
| `license` | Shown in the app. Say whether the presets may be redistributed. |

Only `.milk` files inside the zip are installed. Folder structure inside the zip is flattened.

#### Clean up a large collection first

Old collections contain duplicates and presets whose shaders won't run. Check and curate before
packing:

```bash
cd Rhythm/native/rhythm-viz
cargo run --release --bin milkcheck -- "/path/to/presets" --glsl out_glsl --report report.tsv
# validate out_glsl/*.frag with glslangValidator, writing "OK<TAB>path" / "FAIL<TAB>path<TAB>error" lines to val.txt
python ../../../rhythm-viz-presets/tools/curate.py report.tsv val.txt out_glsl curated/
```

`curate.py` keeps presets whose code compiles and whose shaders pass glslang, and drops duplicates.
On a 52,000-preset collection this kept about 40,000.

#### Licences

Most MilkDrop presets were shared by their authors for personal use, with no explicit licence.
Keep packs of other people's presets on your own server for your own devices. Only publish a pack
when its presets' licence allows redistribution.

---

## Layers

Tap the **layers** icon in the visualizer to open **Layers**. The base preset is layer 1, and you can
add up to 11 more on top (**Layers n/12**).

**Add layer** offers:

| Layer type | What it is |
|---|---|
| **MilkDrop preset** | Any installed preset, drawn into its own layer |
| **Classic style** | One of the 10 built-in Classic styles, in your theme colours |
| **Video loop from file…** | A video from your phone (see [Video layers](#video-layers)) |
| **Video loop from Pixabay…** | Search and download free clips with your own Pixabay key |

Each layer has:

- **Blend**: Luma key (default, best for stacking), Screen, Lighten, Add, Normal, Multiply or Darken.
  Luma key with auto exposure keeps a deep stack from washing out to white.
- **Opacity**.
- **Reacts to**: Always, Bass, Mids or Treble, and how strongly. A bass-reactive layer pulses with
  the kick.
- **Shows**: when the layer appears, with a fade:
  - **From start**
  - **After phrases**: after N phrases (a phrase is 4 bars) from the start of the song
  - **Drops**, **Builds** or **Breaks**: only during those sections of the song
  - **Intro & finale**: on through the intro and first chorus, out for the middle, back from the
    build into the final drop and for the last three phrases (VJ bookends)
- **Replace**, **Random** or **Remove**. **Remove all** clears every extra layer.

**Build-up: bring layers in one by one** sets every layer's entry at once: **All at once**, or one
new layer every 1, 2 or 4 phrases.

### Video layers

- **From file**: pick any video Android can play (MP4/H.264, WebM/VP8/VP9 and so on). It is copied
  into Rhythm's private storage, so it keeps working if you delete the original. Videos loop
  without sound.
- **From Pixabay**: get a free API key at
  [pixabay.com/api/docs](https://pixabay.com/api/docs/) and paste it the first time you open the
  browser. Searches are cached for 24 hours. A clip is downloaded only when you tap it.

Video layers default to Luma key at 75%. For video, the key adapts to each clip: dark clips are
lifted and only their bright parts show, and bright full-frame clips (neon tunnels and the like) keep
their highlights. Several clips can stack over a preset without washing out to white or grey.
Switch a clip to Screen for a softer, hazier look.

### Mapping

Every layer, including the base, has a **Mapping**: a mathematical re-mapping of where the layer
is sampled before it's blended. It works on presets, Classic styles and videos alike, and combines
with any blend mode. **Detail** (1–6) sets folds, segments, tiles or iterations. All mappings react
to the music: bass and beats push zoom and displacement, mids turn and twist, treble widens.

| Mapping | What it does |
|---|---|
| Fractal mirror | Kaleidoscopic IFS: fold, shift, rotate, scale, repeated |
| Kaleidoscope | Mirrored polar segments |
| Polar | Unwraps the layer around the centre |
| Log-polar | Droste-like spiral zoom that never ends |
| Tunnel | Depth from distance to the centre |
| Sphere | The layer wrapped onto a lit, rotating sphere |
| Warp | Noise domain warping |
| Möbius | Chained Möbius transforms of the complex plane |
| Conformal | Complex power maps (z^n) |
| Raymarched | A rotating signed-distance shape (sphere/box/torus) with tri-planar projection |
| Luma displace | The layer's own brightness gradient pushes the image |
| Truchet | Arc tiles that flip over time |
| Hex tiles | Each hexagon shows a rotated copy |
| Flow advection | The image dragged along a curl-noise flow field |
| Reaction-diffusion | A live Gray-Scott simulation masks and displaces the layer; beats seed new growth |

**Sync to beat** (on by default) puts the layer on a shared tempo clock, so synced layers move in
lockstep with the song's BPM. Unsynced layers each drift at their own pace. **Apply to all** copies
one layer's mapping to the base and every layer.
Clips from Pixabay or similar sites are free to use, but not to redistribute as-is. Rhythm never
bundles clips, and scenes refer to clips by file name only.

---

## Scenes

A scene is the base preset plus all its extra layers and their settings, saved for one song.

1. Play the song and open the visualizer.
2. Set up the base preset and layers.
3. In **Layers**, tap **Save scene for this song**.

From then on, whenever that song plays, the scene loads automatically and auto-change pauses so the
look stays put. When the next song has no scene, the visualizer goes back to normal auto-change.

- To change a scene, edit the layers and tap **Update scene for this song**.
- To delete it, tap **Remove** next to that button.

### Scene files

Scenes are JSON files in the app's private storage, under `files/visualizer/scenes/<song id>.json`:

```json
{
 "version": 1,
 "base": "<preset id>",
 "baseName": "Rhythm - Nebula",
 "layers": [
  {"preset": "<preset id>", "name": "…", "blend": 6, "opacity": 0.9,
   "band": 1, "bandAmount": 1.0, "entry": 2, "entryPhrases": 1, "kind": 0, "style": 0}
 ]
}
```

| Field | Values |
|---|---|
| `blend` | 0 Normal, 1 Add, 2 Screen, 3 Multiply, 4 Lighten, 5 Darken, 6 Luma key |
| `band` | 0 Always, 1 Bass, 2 Mids, 3 Treble |
| `entry` | 0 From start, 1 After `entryPhrases` phrases, 2 Drops, 3 Builds, 4 Breaks, 5 Intro & finale |
| `kind` | 0 MilkDrop preset, 1 Classic (`style` 0–9), 2 Video (`preset` is `video:<file name>`) |
| `fx`, `fxFolds`, `fxSync` | Mapping id 0–15 (table above), detail 1–6, tempo sync. The base layer uses `baseFx`, `baseFxDetail`, `baseFxSync` |

When a scene loads, any layer whose preset or video is no longer on the phone is skipped, and the
rest of the scene still loads.

---

## Auto scenes (touchless)

With **⚙ → Auto scenes** on (the default), every song without a saved scene gets a generated one.
Nothing to set up:

- **What it reads:** the song's analysis (drops, builds, tempo), its genre or style words in the
  title and album (dubstep, riddim, house, ambient…), the album-art colours, and a descriptor of
  every installed preset and video clip.
- **What it decides:** an energy level, a pool of 4 matching base presets (auto-change rotates
  within the pool), mappings (geometric ones for high energy, flowing ones for chill), and 1–5
  layers. The first two layers use **Intro & finale**, so the set opens and closes big: presets, at most one Classic style, and up to two video clips,
  bright clips limited to one. High-energy songs get Fractal mirror, bass-gated layers and layers
  that enter on drops; chill songs get fewer, softer layers.
- **Stable:** the same song gets the same scene. After the first full listen (once the song is
  analysed) the scene is stored and stays put.
- **Reroll and Keep:** in **Layers**, the *Auto scene* card says why the scene looks the way it does.
  **Reroll** generates a different one. **Keep** saves it as a normal scene you can edit.
- **Videos:** **⚙ → Use video clips in auto scenes** turns clips off entirely. Per clip, the
  layer card's *Auto scenes* chips choose **Can use** or **Manual only** (never picked
  automatically, only when you add it yourself).

### Descriptors

Presets are matched by look, not at random. `milkdesc` (in `native/rhythm-viz`) runs each preset
headless for a couple of seconds of synthetic music and records motion, reactivity, busyness,
brightness, hue and saturation:

```bash
cargo run --release --bin milkdesc -- /path/to/presets --out descriptors.tsv
python tools/makepack.py ... --desc descriptors.tsv   # each pack zip carries its slice
```

Packs built with `--desc` ship a `descriptors.tsv` that the app keeps when installing. Presets
without one (bundled or imported) are described on the phone in the background, about 5 ms each.
Video clips are measured from three frames when first used; Pixabay clips also keep their tags.

---

## Chromatic aberration

A red/green/blue split that follows the music (red bass, green mids, blue treble) across the whole
app and the visualizer, each with its own strength: **⚙ → App UI** and **⚙ → Visualizer** in the
visualizer (App UI is also under **Settings → Player customisation → Aberration intensity**).
Both default to 50%. The UI part needs
Android 13 or newer; the visualizer part works everywhere.

---

## Song sections and auto-change

Rhythm analyses each song's tempo, beats and 4-bar phrases, and labels sections as intro, build,
drop, break or outro. These drive both layer entry rules and **⚙ → Change presets**:

- **On phrases**: change every N phrases (default 2).
- **On sections**: change when the song moves into a new section.
- **Timer**: change every N seconds.

Section detection works best on music with a clear structure, such as electronic, hip-hop and pop.
On ambient or very free-form tracks, use On phrases or Timer.
