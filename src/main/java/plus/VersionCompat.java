package plus;

import fi.dy.masa.litematica.config.Configs;
import fi.dy.masa.litematica.schematic.conversion.SchematicConversionMaps;
import fi.dy.masa.malilib.config.options.*;
import fi.dy.masa.malilib.util.data.tag.CompoundData;
import fi.dy.masa.malilib.util.data.tag.util.SizeTracker;
import java.io.IOException;
import java.lang.invoke.*;
import java.util.function.DoubleSupplier;

/** Bind changed upstream descriptors once, outside the per-frame and NBT loops. */
public final class VersionCompat {
    private VersionCompat() {}
    private static final MethodHandle ID_TAG;
    private static final MethodHandle INCREMENT;
    static {
        try {
            var lookup=MethodHandles.publicLookup();
            var type=MethodType.methodType(CompoundData.class,CompoundData.class,int.class);
            MethodHandle tag;
            try { tag=lookup.findStatic(SchematicConversionMaps.class,"checkForIdTag",type); }
            catch (NoSuchMethodException older) {
                tag=MethodHandles.dropArguments(lookup.findStatic(SchematicConversionMaps.class,
                        "checkForIdTag",type.dropParameterTypes(1,2)),1,int.class);
            }
            ID_TAG=tag;
            var size=MethodType.methodType(void.class,int.class);
            MethodHandle inc;
            try { inc=lookup.findVirtual(SizeTracker.class,"increment",size); }
            catch (NoSuchMethodException newer) {
                inc=lookup.findVirtual(SizeTracker.class,"increment",size.changeParameterType(0,long.class));
            }
            INCREMENT=inc.asType(size.insertParameterTypes(0,SizeTracker.class));
        } catch (ReflectiveOperationException e) { throw new ExceptionInInitializerError(e); }
    }

    public static void increment(SizeTracker tags,int amount) throws IOException {
        try { INCREMENT.invokeExact(tags,amount); }
        catch (IOException | RuntimeException | Error e) { throw e; }
        catch (Throwable e) { throw new IOException(e); }
    }

    public static CompoundData checkId(CompoundData data,int version) {
        try { return (CompoundData)ID_TAG.invokeExact(data,version); }
        catch (RuntimeException | Error e) { throw e; }
        catch (Throwable e) { throw new IllegalStateException(e); }
    }

    private static Object field(Class<?> owner,String name) {
        try { return owner.getField(name).get(null); }
        catch (NoSuchFieldException e) { return null; }
        catch (IllegalAccessException e) { throw new IllegalStateException(e); }
    }

    private static DoubleSupplier width(String name) {
        Object value=field(Configs.Visuals.class,name);
        if (value instanceof ConfigDouble d) return d::getDoubleValue;
        return ((ConfigFloat)value)::getFloatValue;
    }

    private static final DoubleSupplier NORMAL=width("SCHEMATIC_OVERLAY_OUTLINE_WIDTH");
    private static final DoubleSupplier THROUGH=width("SCHEMATIC_OVERLAY_OUTLINE_WIDTH_THROUGH");
    private static final ConfigBoolean AGE=(ConfigBoolean)field(Configs.Visuals.class,"IGNORE_CROP_AGE");
    private static final ConfigInteger LIMIT=(ConfigInteger)java.util.Objects.requireNonNullElseGet(
            field(Configs.InfoOverlays.class,"VERIFIER_ERROR_HIGHLIGHT_MAX_POSITIONS"),
            () -> field(Configs.InfoOverlays.class,"VERIFIER_ERROR_HILIGHT_MAX_POSITIONS"));

    public static boolean ignoreAge() { return AGE!=null && AGE.getBooleanValue(); }
    public static int highlightLimit() { return LIMIT.getIntegerValue(); }
    public static float outlineWidth(boolean through) { return (float)(through?THROUGH:NORMAL).getAsDouble(); }
}
