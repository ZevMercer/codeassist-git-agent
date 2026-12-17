package com.zev.gitagent;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.Status;
import org.eclipse.jgit.dircache.*;
import org.eclipse.jgit.lib.*;
import org.eclipse.jgit.revwalk.*;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.treewalk.*;
import org.eclipse.jgit.transport.*;

/** One operation, one exact worktree. No upward discovery, init, CLI, or implicit staging. */
public final class Repo implements AutoCloseable {
    public static final class Stop extends Exception {
        Stop(String reason) { super(reason); }
    }
    static void require(boolean ok, String reason) throws Stop {
        if (!ok) throw new Stop(reason);
    }
    public static final class View {
        public final String branch;
        public final ObjectId head;
        public final SortedMap<String,String> files = new TreeMap<>();
        public final Set<String> conflicts;
        public final Set<String> blocked = new TreeSet<>();
        View(String branch, ObjectId head, Status s) {
            this.branch = branch;
            this.head = head;
            conflicts = new TreeSet<>(s.getConflicting());
            add(s.getChanged(),"M"); add(s.getModified(),"M");
            add(s.getAdded(),"A"); add(s.getUntracked(),"A");
            add(s.getRemoved(),"D"); add(s.getMissing(),"D");
            add(conflicts,"!");
        }
        private void add(Set<String> paths, String code) {
            for (String path : paths) {
                if (allowed(path)) files.put(path,code); else blocked.add(path);
            }
        }
    }
    private final Repository db;
    private final Git git;
    private final Path root;
    private static final Set<String> SKIP = new HashSet<>(Arrays.asList(
            ".git", ".platform", "build", ".gradle", ".kotlin", "cache", ".cache", "caches", "__pycache__",
            ".idea", ".cxx", ".externalnativebuild", "out", "node_modules", ".codeassist", "local.properties",
            ".env", ".ds_store", "target", "bin", "dist", ".pytest_cache", ".mypy_cache", ".android"));
    private static boolean allowed(String path) {
        if (path.isEmpty() || path.contains("\\") || path.matches("(?s).*[\\p{Cc}\\p{Cf}].*")) return false;
        for (String part : path.toLowerCase(Locale.ROOT).split("/",-1)) {
            if (part.isEmpty() || part.equals(".") || part.equals("..") || SKIP.contains(part)
                    || part.endsWith(".cache") || part.endsWith(".tmp") || part.endsWith(".class")
                    || part.endsWith(".jks") || part.endsWith(".keystore") || part.endsWith(".apk")
                    || part.endsWith(".pyc") || part.endsWith(".swp") || part.endsWith("~")) return false;
        }
        return true;
    }
    public Repo(String project) throws Exception {
        root = Paths.get(project).toRealPath();
        Path dot = root.resolve(".git");
        require(Files.isDirectory(dot,LinkOption.NOFOLLOW_LINKS) && Files.isRegularFile(dot.resolve("HEAD"),LinkOption.NOFOLLOW_LINKS),
                "Buka root repo Git biasa (bukan subfolder, worktree tertaut, atau repo bare).");
        db = new FileRepositoryBuilder().setGitDir(dot.toFile()).setWorkTree(root.toFile()).setMustExist(true).build();
        git = Git.wrap(db);
    }
    /** Start from HEAD, never from the user's staging area. Edit identical exact paths in
     * a temporary tree and in the locked index, preserving all unrelated index entries. */
    public String commit(View shown, List<String> selected, String message, String name, String email) throws Exception {
        guard(shown);
        require(!selected.isEmpty() && !message.trim().isEmpty(),"Pilih file dan isi pesan commit.");
        require(!name.trim().isEmpty() && email.matches("[^@\\s<>]+@[^@\\s<>]+") && !name.matches("(?s).*[<>\\p{Cc}].*"),
                "Isi nama dan email valid di Settings → Git Agent.");
        require(!db.getConfig().getBoolean("commit","gpgSign",false),"Repo mewajibkan tanda tangan; commit dihentikan.");
        Set<String> paths = new TreeSet<>(selected);
        Status status = git.status().call();
        View now = new View(branch(),shown.head,status);
        require(status.getConflicting().isEmpty() && now.files.keySet().containsAll(paths)
                && shown.files.keySet().containsAll(paths),"Pilihan tidak valid, diabaikan, atau status berubah.");
        DirCache index = db.lockDirCache();
        try (ObjectReader reader = db.newObjectReader(); ObjectInserter writer = db.newObjectInserter();
             RevWalk walk = new RevWalk(db)) {
            RevCommit parent = shown.head == null ? null : walk.parseCommit(shown.head);
            DirCache base = parent == null ? DirCache.newInCore() : DirCache.read(reader,parent.getTree());
            DirCacheEditor tree = base.editor(), next = index.editor();
            for (String path : paths) {
                require(shown.files.get(path).equals(now.files.get(path)),"Status pilihan berubah.");
                DirCacheEntry old = base.getEntry(path), current = index.getEntry(path);
                require((old==null || regular(old.getFileMode())) && (current==null || (regular(current.getFileMode())
                        && !current.isSkipWorkTree() && !current.isAssumeValid())),"Submodule, link atau indeks khusus ditolak.");
                boolean staged = status.getAdded().contains(path) || status.getChanged().contains(path) || status.getRemoved().contains(path);
                require(!(staged && (status.getModified().contains(path) || status.getMissing().contains(path)
                        || status.getUntracked().contains(path))),"Pilihan memuat versi staged dan unstaged. Pisahkan dulu.");
                Path f = root.resolve(path);
                require(f.toFile().getCanonicalFile().toPath().equals(f),"Path bukan file lokal biasa.");
                if (now.files.get(path).equals("D")) {
                    require(old!=null && Files.notExists(f,LinkOption.NOFOLLOW_LINKS),"Penghapusan ambigu. Periksa indeks.");
                    tree.add(new DirCacheEditor.DeletePath(path)); next.add(new DirCacheEditor.DeletePath(path));
                } else {
                    require(Files.isRegularFile(f,LinkOption.NOFOLLOW_LINKS),"Hanya file biasa.");
                    try (TreeWalk tw = new TreeWalk(db)) {
                        tw.addTree(new FileTreeIterator(db)); tw.setRecursive(true);
                        tw.setFilter(org.eclipse.jgit.treewalk.filter.PathFilter.create(path));
                        require(tw.next() && path.equals(tw.getPathString()),"File berubah saat dipilih.");
                        WorkingTreeIterator it = tw.getTree(0,WorkingTreeIterator.class);
                        require(!it.isEntryIgnored() && regular(it.getEntryFileMode()),"File diabaikan atau bukan file biasa.");
                        final int mode = db.getConfig().getBoolean("core","filemode",true) ? it.getEntryFileMode().getBits()
                                : (current!=null ? current.getRawMode() : FileMode.REGULAR_FILE.getBits());
                        final ObjectId blob;
                        long size = it.getEntryContentLength();
                        try (InputStream in = it.openEntryStream()) { blob = writer.insert(Constants.OBJ_BLOB,size,in); }
                        require(!staged || (current!=null && current.getObjectId().equals(blob)),"Isi staged berbeda.");
                        for (DirCacheEditor editor : Arrays.asList(tree,next)) editor.add(new DirCacheEditor.PathEdit(path) {
                            @Override public void apply(DirCacheEntry e) { e.setFileMode(FileMode.fromBits(mode)); e.setObjectId(blob); e.setLength(0); }
                        }.setReplace(false));
                    }
                }
            }
            tree.finish(); next.finish();
            ObjectId treeId = base.writeTree(writer);
            require(parent==null || !parent.getTree().equals(treeId),"Tidak ada perubahan untuk di-commit.");
            CommitBuilder b = new CommitBuilder(); b.setTreeId(treeId);
            if (parent!=null) b.setParentId(parent);
            PersonIdent who = new PersonIdent(name,email);
            b.setAuthor(who); b.setCommitter(who); b.setMessage(message);
            ObjectId id = writer.insert(b); writer.flush(); index.write();
            require(branch().equals(shown.branch),"Branch berubah.");
            RefUpdate u = db.updateRef(Constants.R_HEADS+shown.branch);
            u.setExpectedOldObjectId(parent==null ? ObjectId.zeroId() : parent.getId());
            u.setNewObjectId(id); u.setRefLogIdent(who); u.setRefLogMessage("Git Agent: selected commit",false);
            RefUpdate.Result res = u.update();
            require(res==RefUpdate.Result.NEW || res==RefUpdate.Result.FAST_FORWARD,"HEAD berubah atau terkunci. Periksa Status.");
            require(index.commit(),"Commit sudah dibuat tetapi indeks gagal disimpan. Periksa Status; jangan ulangi.");
            return "Commit " + id.name().substring(0,10) + " · " + paths.size() + " file";
        } finally { index.unlock(); }
    }
    private static boolean regular(FileMode mode) {
        return mode.equals(FileMode.REGULAR_FILE.getBits()) || mode.equals(FileMode.EXECUTABLE_FILE.getBits());
    }

    public static final class Target {
        public final View view;
        public final String remote, url;
        private Target(View v, String remote, String url) { view=v; this.remote=remote; this.url=url; }
    }
    public Target target(String remote) throws Exception {
        View v = view(); guard(v);
        require(v.head!=null,"Branch belum punya commit.");
        require(remote.matches("[A-Za-z0-9][A-Za-z0-9._-]*"),"Nama remote tidak valid.");
        Config c = db.getConfig();
        String[] urls = c.getStringList("remote",remote,"url");
        require(urls.length==1 && c.getStringList("remote",remote,"pushurl").length==0
                && !c.getBoolean("remote",remote,"mirror",false) && c.getSubsections("url").isEmpty(),
                "Pilih satu remote biasa tanpa pushurl, mirror, atau rewrite URL.");
        String url = urls[0];
        require(url.matches("https://github[.]com/[a-zA-Z0-9-]+/[a-zA-Z0-9_-][a-zA-Z0-9_.-]*/?"),
                "Gunakan https://github.com/OWNER/REPO.git tanpa kredensial.");
        HttpConfig http = new HttpConfig(c,new URIish(url));
        require(http.isSslVerify() && http.getExtraHeaders().isEmpty() && http.getCookieFile()==null,
                "Periksa verifikasi TLS, cookie, dan header Git.");
        return new Target(v,remote,url);
    }
    private void recheck(Target t) throws Exception {
        guard(t.view);
        require(t.url.equals(target(t.remote).url),"Tujuan berubah. Konfirmasi ulang.");
    }
    String push(Target t, Transport tx) throws Exception {
        recheck(t);
        String ref = Constants.R_HEADS + t.view.branch;
        RemoteRefUpdate update = new RemoteRefUpdate(db,ref,t.view.head,ref,false,null,null);
        PushResult result = tx.push(NullProgressMonitor.INSTANCE,Collections.singletonList(update));
        RemoteRefUpdate actual = result.getRemoteUpdate(ref);
        require(actual!=null,"Remote tidak mengonfirmasi push. Periksa GitHub dulu.");
        switch (actual.getStatus()) {
            case OK: return "Push berhasil: " + t.view.branch;
            case UP_TO_DATE: return "Remote sudah sama.";
            case REJECTED_NONFASTFORWARD: throw new Stop("Push ditolak: riwayat remote berbeda. Tidak ada force push.");
            default: throw new Stop("Push ditolak: " + actual.getStatus().name() + ". Periksa izin dan proteksi branch.");
        }
    }

    private void clean() throws Exception {
        Status s = git.status().call();
        if (!s.getConflicting().isEmpty()) throw new Stop("Konflik:\n"+String.join("\n",s.getConflicting()));
        require(!s.hasUncommittedChanges() && Collections.disjoint(s.getUntracked(),new View(branch(),null,s).files.keySet()),"Pull dibatalkan. Simpan dan commit perubahan serta file baru dulu. Lihat Git Status.");
    }
    String pull(Target t, Transport tx) throws Exception {
        recheck(t); clean();
        String ref = Constants.R_HEADS + t.view.branch;
        tx.setTagOpt(TagOpt.NO_TAGS); tx.setRemoveDeletedRefs(false); tx.setCheckFetchedObjects(true);
        FetchResult fetched = tx.fetch(NullProgressMonitor.INSTANCE,Collections.singletonList(new RefSpec(ref)));
        Ref tip = fetched.getAdvertisedRef(ref);
        require(tip!=null && tip.getObjectId()!=null,"Branch tidak ditemukan di remote.");
        recheck(t); clean();
        try (RevWalk walk = new RevWalk(db)) {
            RevCommit here = walk.parseCommit(t.view.head), there = walk.parseCommit(tip.getObjectId());
            if (walk.isMergedInto(there,here)) return "Tidak ada commit baru untuk ditarik.";
            if (!walk.isMergedInto(here,there)) {
                // In-core analysis only: never write a merge result, conflict markers or a merge commit.
                org.eclipse.jgit.merge.ResolveMerger check = (org.eclipse.jgit.merge.ResolveMerger)
                        org.eclipse.jgit.merge.MergeStrategy.RECURSIVE.newMerger(db,true);
                if (!check.merge(here,there) && !check.getUnmergedPaths().isEmpty())
                    throw new Stop("Konflik:\n"+String.join("\n",check.getUnmergedPaths()));
                throw new Stop("Riwayat bercabang. Pull hanya fast-forward; periksa manual.");
            }
            // JGit can replace ignored files on checkout. Reject collisions even when status is clean.
            try (TreeWalk diff = new TreeWalk(db)) {
                diff.addTree(here.getTree()); diff.addTree(there.getTree()); diff.setRecursive(true);
                diff.setFilter(org.eclipse.jgit.treewalk.filter.TreeFilter.ANY_DIFF);
                while (diff.next()) {
                    String path = diff.getPathString(); Path file = root.resolve(path);
                    require(allowed(path) && file.toFile().getCanonicalFile().toPath().equals(file)
                            && (diff.getRawMode(0)==0 || regular(diff.getFileMode(0)))
                            && (diff.getRawMode(1)==0 || regular(diff.getFileMode(1))),
                            "Pull dihentikan: path terproteksi, link, atau submodule.");
                    if (diff.getRawMode(0)==0) {
                        require(Files.notExists(file,LinkOption.NOFOLLOW_LINKS),"Konflik:\n"+path);
                        for (Path p=file.getParent(); !p.equals(root); p=p.getParent())
                            require(Files.notExists(p) || Files.isDirectory(p,LinkOption.NOFOLLOW_LINKS),"Konflik:\n"+path);
                    } else {
                        DirCacheEntry entry = db.readDirCache().getEntry(path);
                        require(entry!=null && !entry.isAssumeValid() && !entry.isSkipWorkTree()
                                && Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS),"Konflik:\n"+path);
                        // Check bytes too, even if the index stat cache says clean. Fail closed on filters.
                        try (InputStream in = Files.newInputStream(file)) {
                            ObjectId actual = new ObjectInserter.Formatter().idFor(Constants.OBJ_BLOB,Files.size(file),in);
                            require(actual.equals(diff.getObjectId(0)),"Konflik:\n"+path);
                        }
                    }
                }
            }
            recheck(t); clean();
            try {
                org.eclipse.jgit.api.MergeResult result = git.merge().include(there)
                        .setFastForward(org.eclipse.jgit.api.MergeCommand.FastForwardMode.FF_ONLY).call();
                require(result.getMergeStatus().isSuccessful(),"Pull dihentikan: " + result.getMergeStatus().name());
                return "Pull berhasil: " + t.view.branch + " · " + there.name().substring(0,10) + ". Buka ulang project.";
            } catch (org.eclipse.jgit.api.errors.CheckoutConflictException conflict) {
                throw new Stop("Konflik:\n"+String.join("\n",conflict.getConflictingPaths()));
            }
        }
    }

    /** Caller supplies an approved snapshot. Never pass a remote name to Transport.open:
     * that could load arbitrary push refspecs, a mirror, or an alternate destination. */
    public String sync(Target approved, boolean pushing, char[] password) throws Exception {
        require(approved!=null,"Konfirmasi diperlukan.");
        recheck(approved);
        checkAuth(approved,password);
        URIish uri = new URIish(approved.url);
        UsernamePasswordCredentialsProvider provider = new UsernamePasswordCredentialsProvider("x-access-token",password);
        try (Transport tx = Transport.open(db,uri)) {
            require(tx instanceof TransportHttp,"Transport HTTPS tidak tersedia.");
            String base = approved.url.endsWith("/") ? approved.url : approved.url+"/";
            String service = pushing ? "git-receive-pack" : "git-upload-pack";
            // Reject redirects including a different repository on the same host.
            ((TransportHttp)tx).setHttpConnectionFactory(new org.eclipse.jgit.transport.http.JDKHttpConnectionFactory() {
                private void check(java.net.URL u) throws IOException {
                    String value = u.toExternalForm();
                    if (!value.equals(base+"info/refs?service="+service) && !value.equals(base+service))
                        throw new IOException("Unexpected Git endpoint");
                }
                @Override public org.eclipse.jgit.transport.http.HttpConnection create(java.net.URL u) throws IOException {
                    check(u); return super.create(u);
                }
                @Override public org.eclipse.jgit.transport.http.HttpConnection create(java.net.URL u,java.net.Proxy proxy) throws IOException {
                    check(u); return super.create(u,proxy);
                }
            });
            tx.setTimeout(45);
            tx.setCredentialsProvider(password.length==0 ? null : provider);
            return pushing ? push(approved,tx) : pull(approved,tx);
        } finally { provider.clear(); Arrays.fill(password,'\0'); }
    }

    static String safe(Throwable e) {
        String msg = String.valueOf(e.getMessage());
        for (Throwable c = e.getCause(); c != null; c = c.getCause()) {
            String m = String.valueOf(c.getMessage());
            if (m != null && !m.isEmpty() && !"null".equals(m)) { msg = m; break; }
        }
        String value = msg.replaceAll("://[^/\\s@]+@", "://***@").replaceAll("(?i)(token|password|secret)=([^&\\s]+)", "$1=***");
        return value.length() > 400 ? value.substring(0, 400) + "…" : value;
    }
    /** JGit hides HTTP status behind TransportException; classify it without echoing credentials. */
    static String describeAuthFailure(Throwable e) {
        String msg = safe(e);
        int status = 0;
        String lower = msg.toLowerCase();
        if (msg.contains("401") || lower.contains("not authorized")
                || lower.contains("authentication is required") || lower.contains("bad credentials")) status = 401;
        else if (msg.contains("403") || lower.contains("forbidden")) status = 403;
        else if (msg.contains("404") || lower.contains("not found")) status = 404;
        switch (status) {
            case 401: return "Token GitHub ditolak (HTTP 401). Token salah, kedaluwarsa, atau dihapus — atau tidak berlaku untuk repo ini. Hapus dan simpan token baru di Settings → Git Agent.";
            case 403: return "Token tidak punya izin (HTTP 403). Tambahkan Contents: Read and write, pastikan repo termasuk daftar token, dan cek role/ proteksi branch. Tidak ada yang diubah.";
            case 404: return "Repo tidak ditemukan atau token tidak punya akses (HTTP 404). Cek URL remote dan izin repo. Tidak ada yang diubah.";
            default: return "Remote menolak koneksi: " + msg + ". Periksa internet, URL HTTPS, dan izin token. Tidak ada yang diubah.";
        }
    }
    /** Read-only proof that the stored token is readable and accepted before any write. */
    public String checkAuth(Target t, char[] password) throws Exception {
        require(password.length > 0, "Token belum tersimpan atau terbaca kosong. Hapus lalu simpan ulang di Settings → Git Agent.");
        // Clone: provider.clear() wipes its password array, and sync() still needs the original.
        UsernamePasswordCredentialsProvider provider = new UsernamePasswordCredentialsProvider("x-access-token", password.clone());
        try {
            Collection<Ref> refs = git.lsRemote().setRemote(t.url).setCredentialsProvider(provider).setTimeout(45).call();
            require(!refs.isEmpty(), "Remote tidak menjawab. Periksa internet dan URL HTTPS.");
            for (Ref r : refs) if (r.getName().equals(Constants.R_HEADS + t.view.branch))
                return "Token terbaca dan diterima; remote punya branch " + t.view.branch + ".";
            return "Token terbaca dan diterima; remote belum punya branch " + t.view.branch + ".";
        } catch (Exception e) {
            throw new Stop(describeAuthFailure(e));
        } finally { provider.clear(); }
    }
    public void close() { db.close(); }
    private String branch() throws Exception {
        String ref = db.getFullBranch();
        require(ref != null && ref.startsWith(Constants.R_HEADS) && Repository.isValidRefName(ref),
                "HEAD tidak berada di branch lokal.");
        return ref.substring(Constants.R_HEADS.length());
    }
    public View view() throws Exception {
        return new View(branch(), db.resolve(Constants.HEAD), git.status().call());
    }
    private void guard(View expected) throws Exception {
        require(db.getRepositoryState() == RepositoryState.SAFE && !Files.exists(root.resolve(".git/index.lock")),
                "Repo terkunci atau sedang merge/rebase. Periksa Git Status dulu.");
        require(expected.branch.equals(branch()) && Objects.equals(expected.head,db.resolve(Constants.HEAD)),
                "Branch atau HEAD berubah. Ulangi dari awal.");
        Config c = db.getConfig();
        require(c.getString("core",null,"worktree")==null && c.getString("core",null,"hooksPath")==null
                && !c.getBoolean("core","sparseCheckout",false) && c.getSubsections("filter").isEmpty(),
                "Worktree, hooks, sparse checkout atau filter khusus tidak didukung.");
        for (String hook : Arrays.asList("pre-commit","prepare-commit-msg","commit-msg","post-commit","pre-push","post-merge"))
            require(!Files.exists(root.resolve(".git/hooks/"+hook)),"Hook Git aktif; operasi dihentikan.");
    }
}