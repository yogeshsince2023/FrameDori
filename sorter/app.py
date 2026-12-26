"""Video AutoFilter desktop application."""
from contextlib import redirect_stderr, redirect_stdout
from io import BytesIO, StringIO
import json
from pathlib import Path
from queue import Empty, Queue
from threading import Event, Thread
import os
import shutil
import sys
import time
import tkinter as tk
from tkinter import filedialog, messagebox, simpledialog, ttk

from PIL import Image, ImageTk
import cli
import edit
import feelings
import presets
import reel
import shotplan
from library import DATA, FEELINGS, HERE, NAMES, PLATFORMS, PRESETS, connect, export, merge, platform_key, scan, where

class Progress:
    """File-like that turns the command line's progress text into status-bar updates."""
    def __init__(self, send):
        self.send = send
    def write(self, text):
        if text.strip():
            self.send(text.strip())
    def flush(self):
        pass

def run_cli(args, send=lambda text: None):
    """Run one command of cli.py in this process and return its JSON answer (an {"error": ...} dict on failure)."""
    out = StringIO()
    try:
        with redirect_stdout(out), redirect_stderr(Progress(send)):
            cli.main([str(a) for a in args])
    except SystemExit:
        pass  # cli.fail() already printed the error as JSON
    try:
        return json.loads(out.getvalue())
    except ValueError:
        return {"error": "The command gave no answer."}

def photo(blob, size):
    picture = Image.open(BytesIO(blob))
    picture.thumbnail((size, size))
    return ImageTk.PhotoImage(picture)

class LibraryWindow:
    def __init__(self, window):
        self.root = window
        window.title("Video AutoFilter")
        window.geometry("1170x760")
        window.minsize(900, 560)
        style = ttk.Style()
        style.theme_use("clam")
        style.configure(".", font=("Segoe UI", 10), background="#f5f6f3", foreground="#202825")
        style.configure("Treeview", fieldbackground="white", background="white", rowheight=58)
        style.configure("Treeview.Heading", padding=6)
        style.map("Treeview", background=[("selected", "#205c50")], foreground=[("selected", "white")])
        style.configure("TButton", padding=(10, 6))
        style.configure("Title.TLabel", font=("Segoe UI Semibold", 23))
        self.events = Queue()
        self.stop = Event()
        self.busy = False
        self.watching = None
        self.closing = False
        self.db = None
        self.page = 0
        self.person = 0
        self.images = []
        self.faces = []
        self.issues = []
        self.status = tk.StringVar(value="Choose a folder to index its videos.")
        self.stats = tk.StringVar()
        body = ttk.Frame(window, padding=18)
        body.pack(expand=True, fill="both")
        top = ttk.Frame(body)
        top.pack(fill="x")
        ttk.Label(top, text="Video AutoFilter", style="Title.TLabel").pack(side="left")
        self.folder_btn = self.button(top, "Choose folder…", self.choose, "right")
        self.sort_btn = self.button(top, "Sort into platforms…", self.sort_dialog, "right")
        self.watch_btn = self.button(top, "Stop watching", self.stop_watching, "right")
        self.scan_btn = self.button(top, "Scan folder", self.start_scan, "right")
        self.stop_btn = self.button(top, "Stop", self.stop.set, "right")
        foot = ttk.Frame(body)
        foot.pack(side="bottom", fill="x")   # packed before the lists: a short window can never push the status line out of sight
        self.error_btn=self.button(foot,"View issues",self.show_issues,"right")
        ttk.Label(foot,textvariable=self.status,wraplength=770).pack(side="left")
        self.source = ttk.Label(body)
        self.source.pack(anchor="w")
        ttk.Label(body, textvariable=self.stats, padding=(0,12)).pack(anchor="w")
        mid = ttk.Panedwindow(body, orient="horizontal")
        mid.pack(fill="both", expand=True)
        left, right = ttk.Frame(mid, padding=(0,0,12,0)), ttk.Frame(mid)
        mid.add(left, weight=1)
        mid.add(right, weight=4)
        ttk.Label(left, text="People", font=("Segoe UI Semibold",14)).pack(anchor="w", pady=(0,8))
        actions = ttk.Frame(left)
        actions.pack(side="bottom", fill="x", pady=6)
        self.match_btn = self.button(actions,"Find by photo…",self.find_by_photo)
        self.rename_btn = self.button(actions,"Rename…",self.rename)
        self.merge_btn = self.button(actions,"Merge…",self.merge)
        self.people = self.tree(left, ("clips",), ("Person","Clips"), (150,45), "browse")
        self.people.bind("<<TreeviewSelect>>", self.choose_person)
        filters = ttk.Frame(right)
        filters.pack(fill="x", pady=(0,8))
        self.format = self.combo(filters, "Compatibility", [label for label, _ in PRESETS.values()])
        self.ratio = self.combo(filters, "Display ratio", ["Any ratio"])
        self.kind = self.combo(filters, "Type", ["Photos and videos", "Videos", "Photos"])
        self.feeling = self.combo(filters, "Feeling", ["Any feeling", *FEELINGS])
        pages = ttk.Frame(right)
        pages.pack(side="bottom", fill="x", pady=6)   # before the list, like the footer: tall rows must not push it out of the window
        self.prev_btn=self.button(pages,"Previous",lambda:self.turn(-1))
        self.next_btn=self.button(pages,"Next",lambda:self.turn(1))
        self.page_label=ttk.Label(pages)
        self.page_label.pack(side="left", padx=8)
        self.video_btn=self.button(pages,"Make a video…",self.video_dialog,"right")
        self.copy_btn=self.button(pages,"Copy selected…",self.copy,"right")
        self.feel_btn=self.button(pages,"Find feelings",self.start_feelings,"right")
        self.videos = self.tree(right, ("ratio","dimensions","time","people"), ("File","Ratio","Pixels","Length","People"),
                                (235,65,96,65,145),"extended")
        self.videos.bind("<Double-1>", self.open_video)
        self.videos.bind("<Return>", self.open_video)
        self.videos.bind("<<TreeviewSelect>>", lambda e:self.buttons())
        saved = DATA/"last-folder.txt"
        initial = Path(saved.read_text(encoding="utf-8")) if saved.exists() else HERE.parent/"raw"
        if initial.is_dir():
            self.load(initial)
        else:
            self.buttons()
        window.protocol("WM_DELETE_WINDOW",self.close)
        window.after(100,self.poll)

    def button(self, frame, label, action, side="left"):
        b=ttk.Button(frame,text=label,command=action)
        b.pack(side=side,padx=2)
        return b

    def combo(self, frame, label, values):
        box=ttk.Frame(frame)
        box.pack(side="left",padx=(0,10))
        ttk.Label(box,text=label).pack(anchor="w")
        c=ttk.Combobox(box,values=values,state="readonly",width=24)
        c.current(0)
        c.pack()
        c.bind("<<ComboboxSelected>>",lambda e:self.refresh_videos())
        return c

    def tree(self, frame, cols, labels, widths, mode):
        box=ttk.Frame(frame)
        box.pack(fill="both",expand=True)
        tree=ttk.Treeview(box,columns=cols,selectmode=mode)
        for c,label,width in zip(("#0",*cols),labels,widths):
            tree.heading(c,text=label,anchor="w")
            tree.column(c,width=width,minwidth=38,stretch=c in ("#0","people"))
        bar=ttk.Scrollbar(box,command=tree.yview)
        tree.configure(yscrollcommand=bar.set)
        bar.pack(side="right",fill="y")
        tree.pack(fill="both",expand=True)
        return tree

    def load(self, folder):
        self.folder=folder.resolve()
        if self.db: self.db.close()
        self.db=connect(self.folder)
        self.person=self.page=0
        self.issues=[]
        self.source.config(text=str(self.folder))
        self.format.current(0)
        self.ratio.current(0)
        self.kind.current(0)
        self.feeling.current(0)
        self.reload()
        self.status.set("Select clips to copy. Double-click a clip to play it." if self.total else "Scan this folder to find videos.")

    def choose(self):
        path=filedialog.askdirectory(title="Choose a video folder")
        if path:
            self.load(Path(path))
            (DATA/"last-folder.txt").write_text(str(self.folder),encoding="utf-8")
            self.start_scan()

    def reload(self):
        self.people.delete(*self.people.get_children())
        self.faces.clear()
        self.total=self.db.execute("SELECT count(*) FROM video").fetchone()[0]
        self.people.insert("","end","0",text="All people",values=(self.total,))
        rows=self.db.execute("SELECT p.*,count(a.video) clips FROM person p JOIN appearance a ON p.id=a.person "
                             "GROUP BY p.id HAVING clips>=2 OR p.pinned=1 ORDER BY p.pinned DESC, clips DESC, p.id").fetchall()
        if not rows:  # a small folder: nobody appears twice, so show everyone
            rows=self.db.execute("SELECT p.*,count(a.video) clips FROM person p JOIN appearance a ON p.id=a.person "
                                 "GROUP BY p.id ORDER BY clips DESC, p.id").fetchall()
        for r in rows:
            img=photo(r["portrait"],44)
            self.faces.append(img)
            self.people.insert("","end",str(r["id"]),text=r["name"],image=img,values=(r["clips"],))
        if not self.people.exists(str(self.person)): self.person=0
        self.people.selection_set(str(self.person))
        ratios=[r[0] for r in self.db.execute("SELECT DISTINCT bucket FROM video ORDER BY bucket")]
        self.ratio.configure(values=["Any ratio",*ratios])
        if self.ratio.get() not in ratios: self.ratio.current(0)
        c=self.db.execute("SELECT count(*) n,sum(kind='video') v,sum(kind='photo') p,sum(width<height) vert,"
                          "sum(width>height) land FROM video").fetchone()
        self.stats.set(f"{c['v'] or 0} videos     ·     {c['p'] or 0} photos     ·     {len(rows)} people groups"
                       f"     ·     {c['vert'] or 0} vertical     ·     {c['land'] or 0} landscape")
        self.refresh_videos()

    def choose_person(self,event=None):
        selected=self.people.selection()
        if selected and int(selected[0])!=self.person:
            self.person=int(selected[0])
            self.refresh_videos()

    def turn(self,n):
        self.page+=n
        self.refresh_videos(reset=False)

    def filters(self):
        """What the filter boxes ask for, as library.where takes it."""
        return dict(people=[self.person] if self.person else [], preset=list(PRESETS)[self.format.current()],
                    ratio=self.ratio.get() if self.ratio.current()>0 else None,
                    kind=[None,"video","photo"][self.kind.current()],
                    feeling=None if self.feeling.current()==0 else FEELINGS[self.feeling.current()-1])

    def refresh_videos(self,reset=True):
        if not self.db: return
        if reset: self.page=0
        clause,args=where(**self.filters())
        self.matches=self.db.execute("SELECT count(*) FROM video"+clause,args).fetchone()[0]
        self.videos.delete(*self.videos.get_children())
        self.images.clear()
        for r in self.db.execute(f"SELECT video.*, {NAMES} FROM video"+clause+" ORDER BY path LIMIT 100 OFFSET ?",[*args,self.page*100]):
            img=photo(r["thumbnail"],54)
            self.images.append(img)
            secs=int(r["duration"]) if r["duration"] is not None else None
            time=f"{secs//60}:{secs%60:02}" if secs is not None else "—"
            self.videos.insert("","end",str(r["id"]),text=str(Path(r["path"]).relative_to(self.folder)),image=img,
                               values=(r["bucket"],f'{r["width"]}×{r["height"]}',time,r["names"] or "—"))
        self.page_label.config(text=f"{self.page*100+1}–{min(self.page*100+100,self.matches)} of {self.matches}" if self.matches else "No matching videos")
        self.buttons()

    def buttons(self):
        idle=not self.busy
        for btn,enabled in [(self.folder_btn,idle),(self.scan_btn,idle and self.db),(self.sort_btn,idle and self.db),(self.watch_btn,bool(self.watching)),(self.match_btn,idle and self.db),(self.stop_btn,self.busy and self.job in ("scan","feelings")),
                            (self.video_btn,idle and self.db and self.total),(self.feel_btn,idle and self.db and self.total),
                            (self.rename_btn,idle and self.person),(self.merge_btn,idle and self.person and len(self.faces)>1),
                            (self.copy_btn,idle and self.videos.selection()),(self.prev_btn,self.page>0),
                            (self.next_btn,(self.page+1)*100<getattr(self,"matches",0)),(self.error_btn,self.issues)]:
            btn.state(["!disabled" if enabled else "disabled"])

    def rename(self):
        name=simpledialog.askstring("Rename person","Name",initialvalue=self.people.item(str(self.person),"text"))
        if name and name.strip():
            with self.db: self.db.execute("UPDATE person SET name=?, pinned=1 WHERE id=?",(name.strip(),self.person))
            self.reload()

    def merge(self):
        source=self.person
        dialog=tk.Toplevel(self.root)
        dialog.title("Merge person groups")
        dialog.transient(self.root)
        ttk.Label(dialog,text=f'Combine {self.people.item(str(source),"text")} with',padding=12).pack()
        candidates={f'{r[1]} (#{r[0]})':r[0] for r in self.db.execute("SELECT id,name FROM person WHERE id!=? ORDER BY name",(source,))}
        choice=ttk.Combobox(dialog,state="readonly",values=list(candidates),width=32)
        choice.pack(padx=12,pady=6)
        def apply():
            target=candidates.get(choice.get())
            if target is None: return
            merge(self.db,source,target)
            self.person=target
            dialog.destroy()
            self.reload()
        ttk.Button(dialog,text="Merge into selected group",command=apply).pack(pady=10)
        dialog.grab_set()

    def open_video(self,event):
        if event.type==tk.EventType.ButtonPress and not self.videos.identify_row(event.y): return
        selected=self.videos.selection()
        if selected:
            path=self.db.execute("SELECT path FROM video WHERE id=?",(selected[0],)).fetchone()
            try: os.startfile(path[0])
            except OSError as exc: messagebox.showerror("Open video",str(exc))

    def background(self,job,work):
        self.busy=True
        self.job=job
        self.live=time.monotonic()
        self.stop.clear()
        self.issues=[]
        self.buttons()
        def run():
            try: result=work()
            except Exception as exc: result=("Operation failed",[str(exc)])
            self.events.put(("done",result))
        Thread(target=run,daemon=True).start()

    def start_scan(self):
        def run():
            issues=scan(self.folder,lambda msg:self.events.put(("progress",msg)),self.stop)
            return ("Scan stopped" if self.stop.is_set() else "Scan complete",issues)
        self.status.set("Finding videos…")
        self.background("scan",run)

    def copy(self):
        ids=[int(i) for i in self.videos.selection()]
        destination=filedialog.askdirectory(title="Choose destination for organized copies")
        if not destination: return
        folder,person=self.folder,self.person
        def run():
            # The export runs on its own connection: sqlite3 objects stay on their creating thread.
            from contextlib import closing
            with closing(connect(folder)) as db:
                done,issues=export(db,ids,Path(destination),by="person/ratio" if person else "ratio",
                                   only={person} if person else (),report=lambda m:self.events.put(("progress",m)))
            return (f"Copied {len(done)} of {len(ids)} files to {Path(destination).resolve()}",issues)
        self.background("copy",run)

    def find_by_photo(self):
        photos=filedialog.askopenfilenames(title="Choose clear photos of ONE person (more photos = better matches)",
                                           filetypes=[("Photos","*.jpg *.jpeg *.png *.webp *.bmp *.heic"),("All files","*.*")])
        if not photos: return
        name=simpledialog.askstring("Find by photo","Name for this person",parent=self.root)
        if not name or not name.strip(): return
        folder=self.folder
        def run():
            args=["match",folder,photos[0],name.strip()]
            for extra in photos[1:]: args+=["--also",extra]
            result=run_cli(args,lambda m:self.events.put(("progress",m)))
            if "error" in result: return ("Find by photo failed",[result["error"]])
            self.found=result["person"]
            return (f"Found {result['files']} files with {name.strip()} (weakest match {result['weakest']}). "
                    "Check them in the list; use a clearer photo if some are wrong.",[])
        self.status.set("Comparing the face with every face in this folder…")
        self.background("match",run)

    def sort_dialog(self):
        existing={platform_key(d.name) for d in self.folder.iterdir() if d.is_dir()} - {None}
        d=tk.Toplevel(self.root)
        d.title("Sort into platform folders")
        d.transient(self.root)
        d.geometry("620x610")
        body=ttk.Frame(d,padding=14)
        body.pack(fill="both",expand=True)
        ttk.Label(body,text="Copies each file into the folder of the platform it fits.\n"
                  "Your originals are never moved or changed.",justify="left").pack(anchor="w")
        saved_row=ttk.Frame(body,padding=(0,8,0,2))
        saved_row.pack(fill="x")
        ttk.Label(saved_row,text="Saved rules: ").pack(side="left")
        saved=ttk.Combobox(saved_row,values=sorted(presets.load()),state="readonly",width=22)
        saved.pack(side="left")
        ticks={}
        for key,(_,shapes) in PLATFORMS.items():
            ticks[key]=tk.BooleanVar(value=key in existing or (not existing and key in ("instagram","facebook","youtube")))
            ttk.Checkbutton(body,text=f"{key.title()}   ({', '.join(shapes)})",variable=ticks[key]).pack(anchor="w",pady=1)
        ttk.Label(body,text="Another platform (optional), one per line, e.g.  Snapchat = 9:16",padding=(0,10,0,2)).pack(anchor="w")
        extra=tk.Text(body,height=3,width=60,font=("Segoe UI",10))
        extra.pack(anchor="w")
        row=ttk.Frame(body,padding=(0,10,0,6))
        row.pack(fill="x")
        ttk.Label(row,text="Sort: ").pack(side="left")
        kind=ttk.Combobox(row,values=["Videos","Photos","Videos and photos"],state="readonly",width=18)
        kind.current(0)
        kind.pack(side="left")
        skip_dups=tk.BooleanVar(value=True)
        skip_bad=tk.BooleanVar(value=True)
        watch=tk.BooleanVar(value=False)
        ttk.Checkbutton(body,text="Skip identical duplicates (keeps one copy)",variable=skip_dups).pack(anchor="w")
        ttk.Checkbutton(body,text="Skip black or out-of-focus videos",variable=skip_bad).pack(anchor="w")
        ttk.Checkbutton(body,text="Keep watching: every minute, sort anything new in this folder",variable=watch).pack(anchor="w")
        result=tk.Text(body,height=10,width=70,font=("Consolas",9),state="disabled")
        result.pack(fill="both",expand=True,pady=6)
        def show(text):
            result.configure(state="normal")
            result.delete("1.0","end")
            result.insert("1.0",text)
            result.configure(state="disabled")
        def use_saved(_=None):
            p=presets.load().get(saved.get())
            if not p: return
            for on in ticks.values(): on.set(False)
            lines=[]
            for name,shapes in p["rules"].items():
                key=platform_key(name)
                if key and sorted(shapes)==sorted(PLATFORMS[key][1]): ticks[key].set(True)
                else: lines.append(f"{name} = {', '.join(shapes)}")
            extra.delete("1.0","end"); extra.insert("1.0","\n".join(lines))
            kind.current(("video","photo","all").index(p["type"]))
        def save_saved():
            name=simpledialog.askstring("Save these rules","Name (for example a client)",parent=d)
            if not name or not name.strip(): return
            rules={key:list(PLATFORMS[key][1]) for key,on in ticks.items() if on.get()}
            for line in extra.get("1.0","end").splitlines():
                if line.strip():
                    n,_,s=line.partition("=")
                    rules[n.strip()]=[x.strip() for x in s.split(",") if x.strip()]
            try: presets.save(name,rules,("video","photo","all")[kind.current()])
            except ValueError as exc: show(f"Could not save: {exc}"); return
            saved.configure(values=sorted(presets.load())); saved.set(name.strip())
            show(f"Saved as {name.strip()}.")
        def delete_saved():
            if saved.get() and presets.delete(saved.get()):
                show(f"Deleted {saved.get()}.")
                saved.configure(values=sorted(presets.load())); saved.set("")
        saved.bind("<<ComboboxSelected>>",use_saved)
        ttk.Button(saved_row,text="Save these…",command=save_saved).pack(side="left",padx=(8,0))
        ttk.Button(saved_row,text="Delete",command=delete_saved).pack(side="left",padx=4)
        def args(dry):
            a=["sort",self.folder,"--type",("video","photo","all")[kind.current()]]
            if not skip_dups.get(): a.append("--keep-duplicates")
            if not skip_bad.get(): a.append("--keep-low-quality")
            for key,on in ticks.items():
                if on.get(): a+=["--rule",f"{key}={','.join(PLATFORMS[key][1])}"]
            for line in extra.get("1.0","end").splitlines():
                if line.strip(): a+=["--rule",line.replace(" ","")]
            # only the ticked platforms: without this, existing unticked platform folders also receive files
            want=[k for k,on in ticks.items() if on.get()]+[l.split("=")[0].replace(" ","") for l in extra.get("1.0","end").splitlines() if l.strip()]
            a+=["--platforms",",".join(want)]
            return a+(["--dry-run"] if dry else [])
        def go(dry):
            if not any(on.get() for on in ticks.values()) and not extra.get("1.0","end").strip():
                show("Tick at least one platform."); return
            if self.busy: return
            for b in (preview,sortnow): b.state(["disabled"])
            show("Working…")
            command=args(dry)  # read the widgets here: Tk must not be touched from the worker thread
            if watch.get() and not dry:
                self.watching=command
                self.root.after(60000,self.watch_tick)
                self.buttons()
            def run():
                answer=run_cli(command,lambda m:self.events.put(("progress",m)))
                self.events.put(("sorted",(d,show,answer,dry,(preview,sortnow))))
                return ("Sort finished" if "error" not in answer else "Sort failed",[])
            self.background("sort",run)
        buttons=ttk.Frame(body)
        buttons.pack(fill="x")
        preview=ttk.Button(buttons,text="Preview (copies nothing)",command=lambda:go(True))
        sortnow=ttk.Button(buttons,text="Scan and sort now",command=lambda:go(False))
        preview.pack(side="left"); sortnow.pack(side="left",padx=6)
        ttk.Button(buttons,text="Close",command=d.destroy).pack(side="right")

    def start_feelings(self):
        folder=self.folder
        def run():
            from contextlib import closing
            with closing(connect(folder)) as db:   # its own connection: sqlite3 objects stay on their creating thread
                try: got=feelings.analyse(db,lambda m:self.events.put(("progress",m)),self.stop)
                except InterruptedError: return ("Stopped. Nothing was tagged; the sound and motion already measured is kept.",[])
                except ValueError as exc: return ("Find feelings failed",[str(exc)])
            by=", ".join(f"{n} {name}" for name,n in sorted(got["by_feeling"].items(),key=lambda kv:-kv[1]))
            return (f"Feelings found for {got['tagged']} of {got['files']} files"+(f" ({by})" if by else "")+". Use the Feeling box to filter.",got["notes"])
        self.status.set("Reading faces and sound in every clip. The first time can take a while…")
        self.background("feelings",run)

    LENGTHS=(("As long as the song allows (up to 90 s)",None),("15 seconds",15),("30 seconds",30),("45 seconds",45),("60 seconds",60),("90 seconds",90))
    SPEECH=(("No captions","none"),("Words from what people say","speech"))
    LANGS=(("Detect it","auto"),("English","en"),("Hindi","hi"))
    FITS=(("Fill the screen (crops the edges)","crop"),("Keep the whole picture (blurred sides)","blur"))

    def video_dialog(self):
        """Make a video from the selected clips (or all that match the filters) and a song: cuts on the beat, captions in a chosen look."""
        ids=[int(i) for i in self.videos.selection()]
        if ids:
            rows=self.db.execute("SELECT path FROM video WHERE kind='video' AND id IN (%s) ORDER BY path"%",".join("?"*len(ids)),ids).fetchall()
            source=f"the {len(rows)} videos you selected"
        else:
            clause,args=where(**{**self.filters(),"kind":"video"})
            rows=self.db.execute("SELECT video.path FROM video"+clause+" ORDER BY path",args).fetchall()
            source=f"all {len(rows)} videos that match the filters"
        if not rows:
            messagebox.showinfo("Make a video","There are no videos to use. Select some videos in the list, or change the filters."); return
        paths=[r["path"] for r in rows]
        folder=self.folder
        self.status.set("Choose a song, then press Make my video.")
        shapes=list(shotplan.DESTINATIONS)
        d=tk.Toplevel(self.root)
        d.title("Make a video")
        d.transient(self.root)
        d.geometry("840x680")
        d.minsize(780,600)
        bar=ttk.Frame(d,padding=(14,4,14,12))      # packed first, from the bottom: a short window can never hide the buttons
        bar.pack(side="bottom",fill="x")
        ttk.Label(d,textvariable=self.status,wraplength=800,padding=(14,0)).pack(side="bottom",anchor="w")
        result=tk.Text(d,height=6,font=("Consolas",9),state="disabled")
        result.pack(side="bottom",fill="x",padx=14,pady=6)
        body=ttk.Frame(d,padding=14)
        body.pack(fill="both",expand=True)
        ttk.Label(body,text=f"Cuts {source} to the beat of a song and adds captions.\n"
                  "Your originals are never changed: the video is a new file.",justify="left").grid(row=0,column=0,columnspan=2,sticky="w",pady=(0,10))
        form=ttk.Frame(body)
        form.grid(row=1,column=0,sticky="nw")
        look=ttk.Frame(body,padding=(20,0,0,0))
        look.grid(row=1,column=1,sticky="nw")
        music=tk.StringVar()
        title=tk.StringVar()
        keep=tk.BooleanVar(value=False)
        listen=tk.BooleanVar(value=False)
        def show(text):
            result.configure(state="normal"); result.delete("1.0","end"); result.insert("1.0",text); result.configure(state="disabled")
        def row(n,label,widget):
            ttk.Label(form,text=label).grid(row=n,column=0,sticky="w",pady=4,padx=(0,10))
            widget.grid(row=n,column=1,sticky="w",pady=4)
            return widget
        song=ttk.Frame(form)
        ttk.Entry(song,textvariable=music,state="readonly",width=30).pack(side="left")
        which=ttk.Combobox(form,state="disabled",width=34,values=["Best fit for the length"])
        which.current(0)
        def pick(whole_folder):
            chosen=(filedialog.askdirectory(title="Choose a folder of songs",parent=d) if whole_folder else
                    filedialog.askopenfilename(title="Choose a song",parent=d,filetypes=[("Songs"," ".join("*"+e for e in reel.AUDIO)),("All files","*.*")]))
            if not chosen: return
            try: files=reel.tracks(chosen)
            except ValueError as exc: show(str(exc)); return
            music.set(str(Path(chosen)))
            which.configure(values=["Best fit for the length",*[f.name for f in files]],state="readonly" if len(files)>1 else "disabled")
            which.current(0)
        ttk.Button(song,text="Song…",command=lambda:pick(False)).pack(side="left",padx=(6,0))
        ttk.Button(song,text="Folder of songs…",command=lambda:pick(True)).pack(side="left",padx=(4,0))
        row(0,"Soundtrack",song)
        row(1,"Which song",which)
        def box(n,label,items,width=34):
            c=ttk.Combobox(form,values=[t for t,_ in items],state="readonly",width=width)
            c.current(0)
            return row(n,label,c)
        shape=box(2,"Shape",[(shotplan.DESTINATIONS[s][0],s) for s in shapes])
        length=box(3,"Length",self.LENGTHS)
        speech=box(4,"Captions",self.SPEECH)
        language=box(5,"Language spoken",self.LANGS)
        fit=box(6,"Pictures that do not fit",self.FITS)
        row(7,"Title (first 3 seconds)",ttk.Entry(form,textvariable=title,width=36))
        ttk.Checkbutton(form,text="Keep the clips' own sound under the song",variable=keep).grid(row=8,column=0,columnspan=2,sticky="w",pady=(8,0))
        ttk.Checkbutton(form,text="Brief for Claude: also write what people say (slow the first time)",variable=listen).grid(row=9,column=0,columnspan=2,sticky="w")
        ttk.Label(look,text="Look of the captions and title").pack(anchor="w")
        looks=ttk.Combobox(look,values=[edit.THEMES[n]["label"] for n in edit.THEME_NAMES],state="readonly",width=22)
        looks.current(1)
        looks.pack(anchor="w",pady=(2,8))
        picture=ttk.Label(look)
        picture.pack(anchor="w")
        def show_look(_=None):
            png=reel.theme_preview(edit.THEME_NAMES[looks.current()],shapes[shape.current()])
            if png is None:
                picture.configure(image="",text="No preview (FFmpeg is missing)"); return
            img=Image.open(png); img.thumbnail((300,300))
            picture.image=ImageTk.PhotoImage(img)
            picture.configure(image=picture.image,text="")
        looks.bind("<<ComboboxSelected>>",show_look)
        shape.bind("<<ComboboxSelected>>",show_look)
        d.after(50,show_look)
        shown=[]
        def common():
            # Tk must not be touched from the worker thread, so every widget is read here
            if not music.get(): show("Choose a song, or a folder of songs, first."); return None
            a=["--music",music.get(),"--dest",shapes[shape.current()],"--language",self.LANGS[language.current()][1]]
            for p in paths: a+=["--video",p]
            if self.LENGTHS[length.current()][1]: a+=["--seconds",str(self.LENGTHS[length.current()][1])]
            if which.current()>0: a+=["--track",which.get()]
            return a
        def go(args):
            if self.busy: return
            for b in (make_btn,brief_btn,claude_btn): b.state(["disabled"])
            show("Working… the line above shows how far it is.")
            def finish(answer):
                if not d.winfo_exists(): return
                show(self.describe_video(answer))
                for b in (make_btn,brief_btn,claude_btn): b.state(["!disabled"])
                if answer.get("output"):
                    shown[:]=[answer["output"]]
                    open_btn.state(["!disabled"])
            def run():
                try: answer=run_cli(args,lambda m:self.events.put(("progress",m)))
                except Exception as exc: answer={"error":str(exc)}
                self.events.put(("call",lambda:finish(answer)))
                return ("Video finished" if "error" not in answer else "Making the video failed",[])
            self.background("video",run)
        def make():
            a=common()
            if a is None: return
            a=["reel",folder,*a,"--style",edit.THEME_NAMES[looks.current()],"--captions",self.SPEECH[speech.current()][1],
               "--fit",self.FITS[fit.current()][1]]
            if title.get().strip(): a+=["--title",title.get().strip()]
            if keep.get(): a.append("--keep-sound")
            go(a)
        def brief():
            a=common()
            if a is None: return
            out=filedialog.askdirectory(title="Choose a folder for the brief",parent=d)
            if out: go(["reel-brief",folder,*a,"--out",Path(out)/"video-brief"]+(["--listen"] if listen.get() else []))
        def claude():
            if not music.get(): show("Choose the song (or folder of songs) that Claude's edit uses, first."); return
            plan=filedialog.askopenfilename(title="Choose the edit Claude wrote (a .json file)",parent=d,filetypes=[("Edit","*.json"),("All files","*.*")])
            if plan: go(["reel-render",folder,plan,"--music",music.get(),"--out",folder/"edited"/f"reel-{time.strftime('%Y%m%d-%H%M%S')}-claude.mp4"])
        def play():
            try: os.startfile(shown[0])
            except (IndexError,OSError) as exc: messagebox.showerror("Open video",str(exc),parent=d)
        make_btn=ttk.Button(bar,text="Make my video",command=make)
        brief_btn=ttk.Button(bar,text="Brief for Claude…",command=brief)
        claude_btn=ttk.Button(bar,text="Use Claude's edit…",command=claude)
        open_btn=ttk.Button(bar,text="Play the video",command=play,state="disabled")
        make_btn.pack(side="left"); brief_btn.pack(side="left",padx=6); claude_btn.pack(side="left"); open_btn.pack(side="left",padx=6)
        ttk.Button(bar,text="Close",command=d.destroy).pack(side="right")

    @staticmethod
    def describe_video(answer):
        if "error" in answer: return "Could not do that:\n"+answer["error"]
        if "brief" in answer:
            return (f"The brief is ready ({answer['clips_listed']} clips, {answer.get('track','')} at {answer.get('bpm','?')} BPM):\n  {answer['brief']}\n"
                    "Give Claude brief.md and clips.json. Save the edit it writes as a .json file, then press \"Use Claude's edit…\".")
        lines=["Done. Your video:",f"  {answer['output']}",
               f"{answer['shots']} shots, {answer['seconds']:g} s, {answer['pixels']}"+(f", {answer['music']} at {answer['bpm']:g} BPM" if answer.get("music") and answer.get("bpm") else ""),
               f"Sound: {answer['audio']}"]
        cap=answer.get("captions") or {}
        if cap.get("words") or cap.get("texts"):
            lines.append(f"Captions: {cap.get('words',0)} words"+(f", {cap['texts']} title/text" if cap.get("texts") else "")+(f" ({cap['language']})" if cap.get("language") else ""))
        if answer.get("cuts_moved_onto_the_beat"): lines.append(f"{answer['cuts_moved_onto_the_beat']} cuts were moved onto the beat.")
        lines+=answer.get("notes") or []
        return "\n".join(lines)

    def watch_tick(self):
        """While watching, sort whatever is new once a minute (never while another job runs)."""
        if not self.watching: return
        if not self.busy:
            command=self.watching[:]
            def run():
                answer=run_cli(command,lambda m:self.events.put(("progress",m)))
                if "error" in answer: return ("Watching: sort failed — "+answer["error"],[])
                copied=sum(f.get("copied",0) for f in answer["folders"])
                return (f"Watching: {copied} new files sorted" if copied else "Watching: nothing new",[])
            self.background("sort",run)
        self.root.after(60000,self.watch_tick)

    def stop_watching(self):
        self.watching=None
        self.status.set("Stopped watching.")
        self.buttons()

    @staticmethod
    def describe_sort(answer,dry):
        if "error" in answer: return "Could not sort:\n"+answer["error"]
        lines=[("Preview: nothing copied yet." if dry else "Done.")+f"  ({'videos and photos' if answer['type']=='all' else answer['type']+'s'})"]
        for f in answer["folders"]:
            lines.append(f"  {f['folder']:<28} {f['matched']:>5} files   "+(f"{f['would_copy']} to copy" if dry else f"{f['copied']} copied")+
                         (f", {f['already_there']} already there" if f["already_there"] else "")+
                         (f", {f['renamed']} renamed (same name, different photo)" if f.get("renamed") else "")+
                         (f", {f['failed']} failed" if f.get("failed") else ""))
        if not answer["folders"]: lines.append("  No file fits these platforms.")
        if answer.get("duplicates"): lines.append(f"{len(answer['duplicates'])} identical duplicates skipped.")
        if answer.get("low_quality"): lines.append(f"{len(answer['low_quality'])} black or out-of-focus videos skipped.")
        if answer["needs_crop"]: lines.append(f"\n{len(answer['needs_crop'])} files fit no platform as they are (they need a crop) and were not copied.")
        if answer["issues"]: lines.append(f"{len(answer['issues'])} files had problems.")
        lines.append(f"\nFolders are inside: {answer['source']}")
        return "\n".join(lines)

    def poll(self):
        try:
            while True:
                kind,value=self.events.get_nowait()
                if kind=="progress":
                    self.status.set(value)
                    if self.busy and self.job=="scan" and self.db and time.monotonic()-self.live>30:
                        self.live=time.monotonic()
                        keep=self.videos.selection()   # show files as they are scanned, without losing the user's place
                        self.refresh_videos(reset=False)
                        self.videos.selection_set([i for i in keep if self.videos.exists(i)])
                elif kind=="call":
                    value()
                elif kind=="sorted":
                    window,show,answer,dry,widgets=value
                    if window.winfo_exists():
                        show(self.describe_sort(answer,dry))
                        for b in widgets: b.state(["!disabled"])
                else:
                    self.busy=False
                    summary,self.issues=value
                    if self.closing:
                        self.close()
                        return
                    self.reload()
                    found=getattr(self,"found",None)
                    if found and self.people.exists(str(found)):
                        self.people.selection_set(str(found)); self.people.see(str(found))
                    self.found=None
                    self.status.set(summary+(f" · {len(self.issues)} issues" if self.issues else ""))
                    self.buttons()
        except Empty: pass
        self.root.after(100,self.poll)

    def show_issues(self):
        messagebox.showwarning("Files needing attention","\n".join(self.issues[:30])+(f"\n…and {len(self.issues)-30} more" if len(self.issues)>30 else ""))

    def close(self):
        if self.busy:
            self.closing=True
            if self.job in ("scan","feelings"): self.stop.set()
            self.status.set("Finishing the current operation before closing…")
        else:
            if self.db: self.db.close()
            self.root.destroy()

if __name__=="__main__":
    if len(sys.argv)>2 and sys.argv[1]=="--selftest":  # packaged-app check: load both face models, report to a file
        from library import Matcher
        Matcher()
        Path(sys.argv[2]).write_text("models ok")
        sys.exit()
    root=tk.Tk()
    if not (shutil.which("ffmpeg") and shutil.which("ffprobe")):
        messagebox.showwarning("FFmpeg is missing","Videos need FFmpeg (free). Photos work without it.\n\n"
                               "Open PowerShell and run:\n    winget install Gyan.FFmpeg\n\nthen start this app again.")
    LibraryWindow(root)
    root.mainloop()
