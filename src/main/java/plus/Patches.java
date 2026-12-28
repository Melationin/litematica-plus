package plus;

import java.util.List;
import java.util.Set;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

/** Only the pinned Litematica version has the layout expected by these mixins.
 * Preserve original members for compatibility with the original mod's callers. */
public final class Patches implements IMixinConfigPlugin {
    public void onLoad(String pkg) { System.out.println("[Litematica Plus] replaceWorld=" + Boot.WORLD); }
    public String getRefMapperConfig() { return null; }
    public List<String> getMixins() { return null; }
    public void acceptTargets(Set<String> targets, Set<String> others) {}
    public boolean shouldApplyMixin(String target, String mixin) {
        if (mixin.endsWith(".MixinGameRenderer")) return Boot.WORLD;
        if (!mixin.startsWith("plus.mixin.Patch")) return true;
        // Shared helpers allow the printer to run with vanilla world management.
        return Boot.WORLD || target.contains(".gui.GuiSchematicLoad") || target.contains(".schematic.container.") ||
                target.endsWith(".InventoryUtils") || target.endsWith(".EasyPlaceUtils");
    }
    public void preApply(String name, ClassNode target, String mixin, IMixinInfo info) {
        if (!mixin.startsWith("plus.mixin.Patch")) return;
        String resource = "/patches/" + target.name + ".class.bin";
        try (var bytes = Patches.class.getResourceAsStream(resource)) {
            if (bytes == null) throw new IllegalStateException(resource);
            var patch = new ClassNode();
            new ClassReader(bytes).accept(patch, 0);
            if (!target.name.equals(patch.name) || !target.superName.equals(patch.superName))
                throw new IllegalStateException("Incompatible target " + name);
            for (var i : patch.interfaces) if (!target.interfaces.contains(i)) target.interfaces.add(i);
            for (var f : patch.fields) {
                if (target.fields.stream().noneMatch(old -> old.name.equals(f.name) && old.desc.equals(f.desc)))
                    target.fields.add(f);
            }
            for (var m : patch.methods) {
                target.methods.removeIf(old -> old.name.equals(m.name) && old.desc.equals(m.desc));
                target.methods.add(m);
            }
            if (patch.nestMembers != null) {
                if (target.nestMembers == null) target.nestMembers = new java.util.ArrayList<>();
                for (var n : patch.nestMembers) if (!target.nestMembers.contains(n)) target.nestMembers.add(n);
            }
            for (var i : patch.innerClasses)
                if (target.innerClasses.stream().noneMatch(old -> old.name.equals(i.name))) target.innerClasses.add(i);
        } catch (java.io.IOException e) {
            throw new IllegalStateException(name, e);
        }
    }
    public void postApply(String name, ClassNode target, String mixin, IMixinInfo info) {}
}
