# Video Automation: Research and Build Plan

Date: 2026-12-04

## 1. The goal

Build a pipeline that does this:

1. **Ingest.** Connect a folder of raw videos (local, Google Drive or Dropbox).
2. **Sort.** Group clips by person (face clustering). Group clips by fit for each platform (aspect ratio, resolution, duration).
3. **Edit.** Claude writes the script and picks the cuts. The pipeline adds music and captions, then reframes and renders for Instagram and YouTube.
4. **Approve.** The client reviews, comments, and approves or asks for changes. Claude revises from the comments.

## 2. Short answer

- **No single product does all four steps.** Commercial tools (OpusClip, Submagic, Captions, CapCut) cover step 3 well. None of them sort a raw folder by person, and none has a real client-approval loop built in.
- **Open-source parts exist for every step.** The work is gluing them together.
- **Most of step 3 is already installed on this machine** as Claude Code skills (section 5).
- **Recommended path:** a Claude Code skill plus a small Python CLI first. Add a watch folder and a review web page after that. Do not build a SaaS first.

## 3. Existing commercial tools (buy instead of build?)

| Tool | Covers | Gaps for this brief |
|---|---|---|
| OpusClip | Long to short, captions, b-roll, music, auto-post. Has an "AI Producer" chat and a Claude skill. | No sort by person. No client approval. Per-minute pricing. |
| Submagic | Auto captions, emojis, b-roll, Reels/Shorts export. | Works per video, not per folder. |
| Captions.ai | Upload raw footage, pick a style, AI edits. Chat edits. | Same as above. |
| CapCut | Batch clipping, vertical reframe, subtitles. | Manual app. Not automatable. |
| Vizard, Vmaker | Long recording to many clips. | Highlight cutting only. |
| Frame.io, Wipster, Filestage, Ziflow, Dropbox Replay | Client review: timestamped comments, versions, approval. | Review only. No editing. |

**Verdict:** For one client with simple talking-head shorts, OpusClip plus Frame.io may be enough. For an agency workflow (many clients, many people per folder, brand styles, approval loop), build it.

## 4. Open-source building blocks

Repo status (stars, license, last commit) was **not verified**. Check each before you adopt it.

### 4.1 Claude-driven editing (closest to the brief)

| Repo | What it does | Use it for |
|---|---|---|
| [browser-use/video-use](https://github.com/browser-use/video-use) | Claude Code skill. Drop raw footage in a folder, chat, get `final.mp4`. | Reference design for "Claude edits a folder". Study it first. |
| [mcp-video](https://pastorsimon1798.github.io/mcp-video) | MCP server, 26 tools (trim, merge, overlay text, sync audio, export). `uvx mcp-video`. | Gives Claude editing tools without custom code. |
| [Orkas-VideoStudio](https://github.com/BlueSkyID666/Orkas-VideoStudio) | Agent layer over ffmpeg, whisper.cpp, hyperframes. MIT. | Second reference design. |
| affaan-m `video-editing` skill | Full pipeline: FFmpeg, Remotion, ElevenLabs, fal.ai. | Ideas for skill structure. |
| ChatCut | Claude Code edits an editable timeline in ChatCut Desktop. | Use if the client wants an editable project, not only an MP4. |

### 4.2 Long video to shorts pipelines

| Repo | Notes |
|---|---|
| [htekdev/vidpipe](https://github.com/htekdev/vidpipe) | Watches a folder of recordings. Outputs shorts, karaoke captions, social posts. Whisper + FFmpeg. Shorts step needs GitHub Copilot. **Best reference for the watch-folder design.** |
| [mutonby/openshorts](https://github.com/mutonby/openshorts) | MIT. Clip generator, Whisper descriptions and chapters, Gemini-made FFmpeg filters. |
| [Shaarav4795/ClippedAI](https://github.com/Shaarav4795/ClippedAI) | Python OpusClip alternative. Auto crop to 9:16. |
| viral-clips-crew | CrewAI + Whisper. Picks moments, adds subtitles. |
| [gyoridavid/short-video-maker](https://docsearch.algolia.com/mcp/docs/repo/gyoridavid/short-video-maker) | Text to short video with music and captions. MCP server. |
| [NaufalRizqullah/opensource-clipping](https://github.com/NaufalRizqullah/opensource-clipping) | Clipping with MediaPipe face tracking: smooth pan, deadzone, anti-jitter. |

### 4.3 Sort by person (face clustering)

| Repo / library | Notes |
|---|---|
| [deepware/dface](https://github.com/deepware/dface) | MTCNN + FaceNet. Reads video, clusters faces with DBSCAN. Closest ready-made match. |
| aakashks/face-detection-video | facenet_pytorch embeddings + sklearn DBSCAN. |
| [ankuPRK/COFC](https://github.com/ankuPRK/COFC) | Online face clustering for video. |
| InsightFace (`buffalo_l`) | Best embedding quality. **The pretrained weights are licensed for non-commercial research only.** Client work is commercial. Use FaceNet (`facenet-pytorch`) or dlib (`face_recognition`) unless you get a commercial license. |
| `sklearn.cluster.HDBSCAN` | Built into scikit-learn 1.3 and later. No need to pick `eps` as DBSCAN needs. |

Method: sample 1 frame per second. Detect faces. Embed each face. Cluster across the whole folder. Each clip gets the people tags of the clusters it contains. A human names each cluster once ("cluster_3 = Priya"). Save the named centroids so the next folder auto-labels.

### 4.4 Reframe to 9:16, 4:5, 1:1

| Tool | Notes |
|---|---|
| Google AutoFlip (MediaPipe) | Original open-source saliency reframing. Hard to build. |
| [pyautoflip](https://pypi.org/project/pyautoflip/) | pip CLI. Face mode or saliency mode. |
| Vertigo | Python 9:16 studio. MediaPipe "Smart Track" keyframes. |
| autocrop-vertical | YOLOv8 subject detection plus dynamic crop. |

### 4.5 Captions, cuts, scenes, audio

| Tool | Job |
|---|---|
| `faster-whisper` / WhisperX | Transcript with word timestamps. Karaoke captions need word timestamps. |
| [auto-editor](https://pypi.org/project/auto-editor) (WyattBlue) | Cuts silence. Exports to Premiere, Resolve, FCP, Kdenlive, EDL. Useful when the client wants an editable timeline. |
| PySceneDetect | Shot boundaries in b-roll. |
| FFmpeg `loudnorm` | Loudness to -14 LUFS for social. `sidechaincompress` ducks music under speech. |
| Remotion | React video. Animated captions, titles, brand templates. **Needs a paid company license above 3 employees.** |

### 4.6 Music

| Source | Notes |
|---|---|
| Epidemic Sound API | Free prototype tier. Licensed catalog. Sync rights included on paid plans. Safest for monetized client work. |
| Mubert API | Generated royalty-free tracks of any length. |
| ACE-Step 1.5 (local, installed as `acestep` skill) | Free, local generation. Check the output license and quality before you use it for clients. |
| Client's own library folder | Simplest: a `music/` folder tagged by mood and BPM. |

Never use trending commercial songs in client exports. Instagram and YouTube mute or claim them.

### 4.7 Client approval

| Option | Notes |
|---|---|
| Frame.io (V4 API) | Industry standard. Timestamped comments. Comments readable by API, so Claude can act on them. Paid. |
| [elonen/clapshot](https://github.com/elonen/clapshot) | Self-hosted. Rust + Svelte. Frame-accurate comments and drawings. GPL (check v2 or v3). You host it and secure it. |
| n8n "approve clips in Slack" templates | Human-in-the-loop wait step. Reuse the pattern, not the template. |
| Own review page | One page per video: player, comment box with timestamp, Approve and Request Changes buttons. Smallest option to own. |

## 5. Already installed on this machine

Claude Code skills in `~/.claude/skills/` that cover step 3:

| Skill | Covers |
|---|---|
| `claude-video-shorts` | Long to short: WhisperX, face-tracked crop, karaoke captions, hook text, audio normalize. |
| `video-edit` | One-shot edit of a 9:16 short: captions, overlays, zoom punch-ins, music bed, SFX. |
| `video-edit-longform` | Same, for 16:9 YouTube. |
| `claude-video-caption` | Whisper captions, SRT/ASS, burn-in. |
| `claude-video-export` | Platform presets: Reels, Shorts, YouTube, Feed. |
| `claude-video-audio` | Loudness, ducking, silence removal. |
| `reel-script` | Script and hook writing. |
| `acestep`, `elevenlabs` | Music generation, voiceover. |
| `effects`, `remotion-*` | Motion graphics and animated captions. |

Tooling found: FFmpeg 9.0.2, Python 3.12, Node.js. GPU: **RTX 2050, 4 GB VRAM.** That limits local models: use Whisper `small` or `medium` with int8, not `large-v3`. FaceNet clustering runs fine. Local video and image generation models will not fit.

**What is missing:** folder ingest, sort by person, platform-fit sort, one job format that ties it together, and the approval loop. That is the part to build.

## 6. Platform specs

| Target | Aspect | Resolution | Length | Notes |
|---|---|---|---|---|
| Instagram Reels | 9:16 | 1080x1920 | up to 3 min | Keep text out of top 220 px and bottom 420 px (UI covers it). |
| Instagram Feed | 4:5 | 1080x1350 | up to 60 min | |
| YouTube Shorts | 9:16 (or 1:1) | 1080x1920 | up to 3 min | |
| YouTube | 16:9 | 1920x1080 or 3840x2160 | any | |
| All | | | | H.264, AAC 48 kHz, -14 LUFS, 30 fps. |

Check current limits before launch. Platforms change them often.

"Size-wise" sort rules for a raw clip:

- Portrait source (height > width): good for Reels and Shorts as is.
- Landscape source: good for YouTube. Needs a face-tracked crop for Reels. Crop is OK only if the source is at least 1080 px high, or the crop will be soft.
- Duration: under 3 min goes to shorts. Longer goes to YouTube, or gets cut into shorts.
- Reject or flag: under 720p, under 2 s, corrupt, no audio when speech is expected.

## 7. Architecture

The key decision: **Claude never edits pixels. Claude writes a JSON edit plan. A renderer turns the plan into video.** Revisions then cost one small JSON change and one re-render, and every version is reproducible.

```
raw folder ──► 1 INGEST ──► 2 ANALYZE ──► 3 SORT ──► 4 PLAN (Claude) ──► 5 RENDER ──► 6 REVIEW ──► 7 DELIVER
               hash,         ffprobe,      people,     script, cuts,        FFmpeg /       client        approved
               copy,         transcript,   platform    music, captions      Remotion       comments      exports
               dedupe        faces,        buckets     -> edit_plan.json                       │
                             scenes                          ▲                                 │
                                                             └──── changes requested ──────────┘
```

### 7.1 Folder layout

```
video-automation/
  jobs/<client>/<job-id>/
    raw/                  # untouched source, never modified
    analysis/
      clips.json          # ffprobe + transcript + faces + scenes per clip
      people.json         # cluster id -> name, centroid embeddings
    plans/
      v1.edit_plan.json   # Claude's output
      v2.edit_plan.json   # after client feedback
    renders/
      v1/reel.mp4  v1/short.mp4  v1/youtube.mp4
    review/
      feedback.json       # client comments, status
  brand/<client>/         # fonts, colors, logo, caption style, music moods
  music/                  # licensed tracks with mood + BPM tags
  pipeline/               # Python CLI
  .claude/skills/video-agency/SKILL.md
```

### 7.2 `edit_plan.json` (the contract)

```json
{
  "job": "acme-2026-12-04",
  "version": 2,
  "target": "instagram_reel",
  "aspect": "9:16",
  "script": { "hook": "3 mistakes killing your sales", "voiceover": null },
  "segments": [
    { "clip": "raw/IMG_0412.MOV", "in": 3.2, "out": 9.8, "reframe": "face:priya", "zoom": 1.1 },
    { "clip": "raw/IMG_0415.MOV", "in": 0.0, "out": 4.5, "reframe": "center" }
  ],
  "captions": { "style": "brand/acme/caption.json", "source": "transcript", "words_per_line": 3 },
  "music": { "track": "music/upbeat_118bpm.mp3", "duck_db": -18, "fade_out": 1.5 },
  "overlays": [ { "type": "title", "text": "Mistake #1", "at": 0.5, "dur": 2 } ],
  "export": { "res": "1080x1920", "fps": 30, "lufs": -14 }
}
```

Validate it with a JSON Schema before rendering. Bad timestamps from the model must fail early, not mid-render.

### 7.3 Steps in detail

1. **Ingest.** Copy new files into `raw/`. Hash each file (SHA-256) to skip duplicates. Never modify `raw/`.
2. **Analyze** (one pass per clip, cached in `clips.json`):
   - `ffprobe`: width, height, rotation, fps, duration, audio present.
   - `faster-whisper`: transcript with word timestamps.
   - Faces: 1 fps sample, detect, embed, store per-second boxes (the reframe step reuses them).
   - PySceneDetect for b-roll shots. Optional: a vision model describes 3 to 5 keyframes per clip, so Claude can "see" b-roll.
3. **Sort.** HDBSCAN on all face embeddings. Write `people.json`. Ask a human to name new clusters once. Tag clips with people and platform buckets (section 6 rules).
4. **Plan.** Claude gets `clips.json` (transcripts, tags, keyframe descriptions; not the video), the brief, and the brand kit. It writes the script and `edit_plan.json`. Claude reads text and frames cheaply this way. Sending whole videos would be slow and costly.
5. **Render.** FFmpeg for cut, crop, captions (ASS subtitles), music, ducking, loudnorm. Remotion only for animated brand templates. Render one file per target.
6. **Review.** Upload renders to the review tool. The client leaves timestamped comments, then Approve or Request Changes.
7. **Revise.** Comments plus the current plan go to Claude. Claude writes `v{n+1}.edit_plan.json`. Re-render. Repeat until approved.
8. **Deliver.** Copy approved renders to the client's delivery folder. Optional later: auto-post with the YouTube Data API and the Instagram Graph API.

## 8. Skill or automation?

| | Claude Code skill | Standalone automation |
|---|---|---|
| Trigger | You type `/video-agency acme raw/` | Watch folder or schedule |
| Claude | Claude Code session (your plan) | Claude API (pay per token) |
| Effort | Low | Medium: queue, retries, hosting |
| Best for | First 10 to 50 jobs, tuning the style | Volume, many clients |

**Recommendation: both, in order.** The Python CLI does steps 1, 2, 3, 5 and 8 the same way in both modes. Only step 4 (planning) and step 7 (revising) need Claude. Wrap the CLI in a skill first. Move to an API-driven worker later, with no rewrite.

## 9. Build plan

### Phase 0: prove it with installed skills (1 to 2 days)
- Run `claude-video-shorts` and `video-edit` on one real client folder by hand.
- Write down what is wrong or missing. This sets the requirements for the rest.

### Phase 1: analyze and sort CLI (about 1 week)
- `pipeline ingest <folder>`: copy, hash, dedupe.
- `pipeline analyze <job>`: ffprobe, faster-whisper, faces, scenes, into `clips.json`.
- `pipeline sort <job>`: HDBSCAN, `people.json`, platform buckets.
- `pipeline name <job> <cluster> <name>`: label a person once.
- Test: a folder with 3 known people gives 3 clusters, and every clip has the right tags.

### Phase 2: plan and render (about 1 to 2 weeks)
- JSON Schema for `edit_plan.json`.
- `pipeline render <plan>`: FFmpeg graph from the plan (cut, reframe from stored face boxes, ASS captions, music, ducking, loudnorm).
- Skill `video-agency`: reads `clips.json` and the brand kit, writes the script and plan, calls render.
- Brand kit per client: caption style, fonts, colors, logo, music moods.
- Test: the same plan renders the same output twice.

### Phase 3: client approval (about 1 week)
- Pick one: Frame.io API (fastest, paid) or a small review page (FastAPI + HTML video player + timestamped comments + Approve button).
- `pipeline review push <job>` and `pipeline review pull <job>` into `feedback.json`.
- Skill step: comments to a new plan version to re-render.

### Phase 4: automation (when volume needs it)
- Watch folder (`watchdog`) or a Google Drive webhook starts a job.
- Job queue (a SQLite table is enough at first).
- Claude API worker for plan and revise steps.
- Notify the client by email or WhatsApp when a version is ready.
- Optional: auto-post approved videos.

## 10. Risks and open questions

- **Face data is personal data.** Get client consent. Store embeddings per client. Delete them on request.
- **Model licenses.** InsightFace weights are non-commercial. Remotion needs a company license above 3 employees. Check the ACE-Step output license.
- **Music rights.** Use licensed or generated tracks only.
- **Hardware.** 4 GB VRAM is tight. Run Whisper `small`/`medium` int8 locally. Use a cloud GPU (RunPod skill is installed) for big batches.
- **Claude sees text, not video.** Plan quality depends on transcripts and keyframe descriptions. B-roll-heavy jobs need a vision pass.
- **Open questions for you:**
  - What raw content is typical: talking head, events, products, mixed?
  - How many clients and videos per week?
  - Where do clients upload today: Drive, Dropbox, WhatsApp?
  - Does the client need an editable project file (Premiere/Resolve), or only MP4s?
  - Budget for Frame.io or Epidemic Sound, or free and self-hosted only?

## 11. Sources

Not verified beyond search results: repo activity, licenses and star counts.

- [OpusClip: best AI tools to edit raw footage](https://www.opus.pro/blog/best-ai-tools-edit-raw-footage)
- [OpusClip: best AI video editors 2026](https://www.opus.pro/blog/best-ai-video-editors)
- [Buffer: 11 best AI video editors 2026](https://buffer.com/library/ai-video-tools/)
- [Submagic auto video editor](https://www.submagic.co/features/auto-video-editor)
- [Captions: edit with AI](https://captions.ai/features/edit-with-ai)
- [browser-use/video-use](https://github.com/browser-use/video-use)
- [Kapwing: edit videos with Claude Code](https://www.kapwing.com/resources/how-to-edit-videos-with-claude-code-free-ai-video-editing-skill/)
- [mcp-video](https://pastorsimon1798.github.io/mcp-video)
- [ChatCut: Claude video skills and tools](https://chatcut.io/blog/claude-video-skills-and-tools)
- [OpusClip Claude skill](https://www.opus.pro/blog/claude-skills-video-editing)
- [htekdev/vidpipe](https://github.com/htekdev/vidpipe)
- [mutonby/openshorts](https://github.com/mutonby/openshorts)
- [Shaarav4795/ClippedAI](https://github.com/Shaarav4795/ClippedAI)
- [Orkas-VideoStudio](https://github.com/BlueSkyID666/Orkas-VideoStudio)
- [NaufalRizqullah/opensource-clipping](https://github.com/NaufalRizqullah/opensource-clipping)
- [deepware/dface](https://github.com/deepware/dface)
- [ankuPRK/COFC](https://github.com/ankuPRK/COFC)
- [Face clustering with HDBSCAN (blog)](https://act-labs.github.io/posts/facenet-clustering)
- [Google AutoFlip](https://research.google/blog/autoflip-an-open-source-framework-for-intelligent-video-reframing/)
- [pyautoflip](https://pypi.org/project/pyautoflip/)
- [Vertigo](https://sysadmindoc.github.io/projects/Vertigo/)
- [auto-editor](https://pypi.org/project/auto-editor)
- [elonen/clapshot](https://github.com/elonen/clapshot)
- [n8n: approve clips in Slack with two-step approvals](https://n8n.io/workflows/22347-review-and-approve-showbits-clips-in-slack-with-two-step-approvals/)
- [Filestage: Frame.io alternatives](https://filestage.io/blog/frame-io-alternatives)
- [Epidemic Sound developers](https://www.epidemicsound.com/business/developers/)
- [Mubert API use cases](https://mubert.com/api/use-cases)
