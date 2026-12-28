import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.zip.ZipFile;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

/** Compare method bodies without line tables, source paths or constant pool indices. */
public final class BuildPatches {
    private static byte[] method(MethodNode m) {
        ClassWriter out = new ClassWriter(0);
        out.visit(69, 1, "Comparison", null, "java/lang/Object", null);
        m.accept(out);
        return out.toByteArray();
    }

    private static ClassNode read(byte[] bytes) {
        ClassNode node = new ClassNode();
        new ClassReader(bytes).accept(node, ClassReader.SKIP_DEBUG);
        return node;
    }

    public static void main(String[] args) throws IOException {
        Path root = Path.of(args[1]), output = Path.of(args[2]);
        var selected = new java.util.HashSet<String>();
        for (String src : new String[]{"Patch", "PatchApi"}) {
            var text = Files.readString(Path.of("src/main/java/plus/mixin/" + src + ".java"));
            var matcher = java.util.regex.Pattern.compile("\"(fi[.][^\"]+)\"").matcher(text);
            while (matcher.find()) selected.add(matcher.group(1).replace('.', '/') + ".class");
        }
        try (ZipFile base = new ZipFile(args[0]); var files = Files.walk(root)) {
            for (Path path : files.filter(f -> f.toString().endsWith(".class")).toList()) {
                String name = root.relativize(path).toString().replace(java.io.File.separatorChar, '/');
                var entry = base.getEntry(name);
                if (entry == null) continue;
                var before = read(base.getInputStream(entry).readAllBytes());
                var after = read(Files.readAllBytes(path));
                after.methods.removeIf(m -> before.methods.stream().anyMatch(o ->
                        o.name.equals(m.name) && o.desc.equals(m.desc) && Arrays.equals(method(o), method(m))));
                after.fields.removeIf(f -> before.fields.stream().anyMatch(o -> o.name.equals(f.name) && o.desc.equals(f.desc)));
                if (after.methods.isEmpty() && after.fields.isEmpty()) continue;
                if (!selected.remove(name)) throw new IllegalStateException("Missing mixin target " + name);
                System.out.println("Delta " + name + ": " + after.methods.size() + " methods");
                var writer = new ClassWriter(0);
                after.accept(writer);
                Path result = output.resolve(name + ".bin");
                Files.createDirectories(result.getParent());
                Files.write(result, writer.toByteArray());
            }
        }
        if (!selected.isEmpty()) throw new IllegalStateException("Stale mixin targets " + selected);
    }
}
