package plus;

import fi.dy.masa.malilib.gui.widgets.WidgetFileBrowserBase.DirectoryEntry;
import fi.dy.masa.malilib.gui.widgets.WidgetFileBrowserBase.DirectoryEntryType;
import fi.dy.masa.malilib.util.FileUtils;
import fi.dy.masa.litematica.Litematica;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.locks.LockSupport;
import static java.nio.file.StandardWatchEventKinds.*;

/** One index per open browser directory. Only the worker touches the filesystem. */
public final class SchematicIndex implements AutoCloseable {
    public record Result(String query, List<DirectoryEntry> entries) {}
    private record Item(DirectoryEntry entry, String name, String key, String group) {}
    private static final Comparator<Item> ORDER = Comparator
            .comparingInt((Item i) -> i.group!=null ? 1 : i.entry.type()==DirectoryEntryType.DIRECTORY ? 0 : 2)
            .thenComparing(Item::group, Comparator.nullsFirst(String.CASE_INSENSITIVE_ORDER))
            .thenComparing(Item::name).thenComparing(i -> i.entry.getFullPath());

    public final Path root;
    private final DirectoryStream.Filter<Path> files;
    private final Thread worker;
    private volatile boolean closed;
    private volatile String query="";
    private volatile Result result;
    private Result direct;
    private final Map<Path,Item> paths=new HashMap<>();
    private final NavigableSet<Item> sorted=new TreeSet<>(ORDER);
    private final Map<Path,WatchKey> watches=new HashMap<>();
    private WatchService watcher;
    private boolean fallback;
    private String previous="";
    private List<Item> matches=List.of();

    public SchematicIndex(Path root, DirectoryStream.Filter<Path> files) {
        this.root=root;
        this.files=files;
        worker=Thread.ofPlatform().daemon().name("Plus schematic search").unstarted(this::run);
        worker.start();
    }

    public void search(String text) {
        if (!text.equals(query)) {
            query=text;
            LockSupport.unpark(worker);
        }
    }

    public Result current() {
        var value=result;
        return value!=null && value.query.equals(query) ? value : null;
    }

    @Override public void close() {
        closed=true;
        LockSupport.unpark(worker);
    }

    private void run() {
        try {
            try { watcher=root.getFileSystem().newWatchService(); }
            catch (IOException | UnsupportedOperationException e) { fallback=true; }
            long retry=0;
            while (!closed) {
                if (retry==0 || (fallback && System.nanoTime()>=retry)) {
                    rebuild();
                    retry=System.nanoTime()+15_000_000_000L;
                }
                if (watcher!=null && updates()) retry=0;
                if (current()==null && !closed) filter();
                if (current()!=null && !closed && retry!=0) LockSupport.parkNanos(150_000_000L);
            }
        } catch (RuntimeException e) {
            Litematica.LOGGER.warn("Cannot index {}",root,e);
        } finally {
            if (watcher!=null) try { watcher.close(); } catch (IOException ignored) {}
        }
    }

    private void rebuild() {
        watches.values().forEach(WatchKey::cancel);
        watches.clear();
        paths.clear();
        sorted.clear();
        fallback=watcher==null;
        var todo=new ArrayDeque<Path>();
        scan(root,todo);
        publishDirectory();
        if (query.isEmpty()) result=direct;
        while (!todo.isEmpty() && !closed) scan(todo.removeFirst(),todo);
        previous="";
        matches=List.of();
        if (!query.isEmpty()) result=null;
    }

    private void scan(Path dir, ArrayDeque<Path> todo) {
        if (watcher!=null) try {
            watches.put(dir,dir.register(watcher,ENTRY_CREATE,ENTRY_DELETE,ENTRY_MODIFY));
        } catch (IOException | UnsupportedOperationException e) { fallback=true; }
        try (var stream=Files.newDirectoryStream(dir)) {
            for (Path p:stream) {
                if (closed) return;
                add(p,todo);
            }
        } catch (IOException | DirectoryIteratorException e) {
            fallback=true;
        }
    }

    private boolean add(Path p, ArrayDeque<Path> todo) {
        boolean dir=Files.isDirectory(p);
        if (!dir) try {
            if (!files.accept(p)) return false;
        } catch (IOException e) { return false; }
        if (dir && Files.isDirectory(p,LinkOption.NOFOLLOW_LINKS)) todo.addLast(p);
        Path parent=p.getParent();
        Path relative=root.relativize(parent);
        String prefix=parent.equals(root)?null:relative.toString().replace('\\','/')+"/";
        String name=p.getFileName().toString();
        var entry=new DirectoryEntry(dir?DirectoryEntryType.DIRECTORY:DirectoryEntryType.FILE,parent,name,prefix);
        String lower=name.toLowerCase();
        Item item=new Item(entry,lower,FileUtils.getNameWithoutExtension(lower),
                prefix==null?null:relative.getName(0).toString());
        Item old=paths.put(p,item);
        if (old!=null) sorted.remove(old);
        sorted.add(item);
        return true;
    }

    // Coalesce each burst by path. Only newly added subtrees need enumeration.
    private boolean updates() {
        Set<Path> changed=new HashSet<>();
        for (WatchKey key;(key=watcher.poll())!=null && !closed;) {
            Path dir=(Path)key.watchable();
            if (watches.get(dir)!=key) continue;
            for (var event:key.pollEvents()) {
                if (event.kind()==OVERFLOW) return true;
                Path path=dir.resolve((Path)event.context());
                if (event.kind()!=ENTRY_MODIFY || !watches.containsKey(path)) changed.add(path);
            }
            if (!key.reset() && dir.equals(root)) return true;
        }
        if (changed.isEmpty()) return false;
        boolean dirty=false;
        var todo=new ArrayDeque<Path>();
        for (Path p:changed) {
            if (closed) return false;
            Item old=paths.remove(p);
            if (old!=null) {
                dirty=true;
                sorted.remove(old);
                if (old.entry.type()==DirectoryEntryType.DIRECTORY) {
                    watches.entrySet().removeIf(e -> {
                        if (!e.getKey().startsWith(p)) return false;
                        e.getValue().cancel();
                        return true;
                    });
                    paths.entrySet().removeIf(e -> e.getKey().startsWith(p) && sorted.remove(e.getValue()));
                }
            }
            if (Files.exists(p)) dirty|=add(p,todo);
        }
        while (!todo.isEmpty() && !closed) scan(todo.removeFirst(),todo);
        if (dirty) {
            previous="";
            matches=List.of();
            publishDirectory();
            result=null;
        }
        return false;
    }

    private void publishDirectory() {
        direct=new Result("",sorted.stream().filter(i -> i.group==null).map(Item::entry).toList());
    }

    private void filter() {
        String text=query;
        if (text.isEmpty()) {
            result=direct;
            return;
        }
        boolean narrow=!previous.isEmpty() && text.startsWith(previous) && !text.contains("|");
        Iterable<Item> source=narrow?matches:sorted;
        String[] terms=text.split("\\|");
        var found=new ArrayList<Item>();
        var entries=new ArrayList<DirectoryEntry>();
        for (Item item:source) {
            if (closed || text!=query) return;
            for (String term:terms) if (item.key.contains(term)) {
                found.add(item);
                entries.add(item.entry);
                break;
            }
        }
        previous=text;
        matches=found;
        result=new Result(text,List.copyOf(entries));
    }
}
