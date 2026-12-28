package fi.dy.masa.litematica.gui.thumbnail;

import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import com.google.gson.*;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.ResourceProvider;

/** Direct access to the built-in pack. Never resolve against the active pack stack. */
public final class PreviewAtlas {
    private static PreviewAtlas instance;
    private final ResourceProvider vanilla;
    private final Map<String, Faces> blocks = new ConcurrentHashMap<>();
    private final Map<String, int[]> textures = new ConcurrentHashMap<>();
    private final Map<String, JsonObject> models = new ConcurrentHashMap<>();
    private static final java.util.regex.Pattern VALID = java.util.regex.Pattern.compile("[a-z0-9_]+");
    private static final Faces EMPTY = new Faces(null,null,null);
    private static final int[] MISSING = new int[0];

    public static PreviewAtlas get() {
        if (instance == null) instance = new PreviewAtlas(Minecraft.getInstance().getVanillaPackResources().asProvider());
        return instance;
    }

    private PreviewAtlas(ResourceProvider vanilla) { this.vanilla = vanilla; }

    record Faces(Face top, Face east, Face south, Face bottom, Face west, Face north) {
        Faces(Face top, Face east, Face south) { this(top,east,south,top,east,south); }
    }

    record Face(int[] pixels, int tint, Face under, boolean glass, boolean translucent) {
        int sample(double u, double v, int size) {
            int offset = (1024 - 4*size*size)/3;
            int i = Math.clamp((int)(u*size), 0, size-1);
            int j = Math.clamp((int)(v*size), 0, size-1);
            int pixel = pixels[offset+j*size+i];
            if ((pixel >>> 24) < (translucent ? 1 : 32)) return under == null ? 0 : under.sample(u,v,size);
            if (tint == -1) return pixel;
            int r = ((pixel >> 16)&255)*((tint >> 16)&255)/255;
            int g = ((pixel >> 8)&255)*((tint >> 8)&255)/255;
            int b = (pixel&255)*(tint&255)/255;
            return (pixel & 0xff000000) | r<<16 | g<<8 | b;
        }
    }

    Faces lookup(String id) {
        if (!id.startsWith("minecraft:") || id.endsWith(":air") || id.endsWith("_air") || id.endsWith(":structure_void")) return null;
        String name = id.substring(10);
        if (name.length() > 128 || !VALID.matcher(name).matches()) return null;
        var faces = blocks.computeIfAbsent(name, this::load);
        return faces == EMPTY ? null : faces;
    }

    private JsonObject json(String file) {
        return models.computeIfAbsent(file, path -> {
            try (var in = vanilla.open(Identifier.withDefaultNamespace(path + ".json"));
                 var reader = new InputStreamReader(in, StandardCharsets.UTF_8)) {
                return JsonParser.parseReader(reader).getAsJsonObject();
            } catch (IOException e) { return new JsonObject(); }
        });
    }

    private Faces load(String name) {
        if (name.equals("water") || name.equals("lava")) {
            var f = texture("block/"+name+"_still",name.equals("water") ? 0x3f76e4 : -1,null);
            return f == null ? EMPTY : new Faces(f,f,f);
        }
        String model = "block/" + name;
        if (!json("models/"+model).has("textures")) {
            var state = json("blockstates/"+name);
            var variants = state.getAsJsonObject("variants");
            if (variants != null && !variants.isEmpty()) {
                var variant = variants.entrySet().iterator().next().getValue();
                if (variant.isJsonArray()) variant = variant.getAsJsonArray().get(0);
                if (variant.isJsonObject() && variant.getAsJsonObject().has("model"))
                    model = variant.getAsJsonObject().get("model").getAsString();
            }
        }
        Map<String,String> refs = new HashMap<>();
        JsonArray elements = null;
        for (int i=0; i<12; i++) {
            var obj = json("models/"+model.replace("minecraft:",""));
            if (obj.has("textures")) obj.getAsJsonObject("textures").entrySet().forEach(
                    e -> { if (e.getValue().isJsonPrimitive()) refs.putIfAbsent(e.getKey(), e.getValue().getAsString()); });
            if (elements == null) elements = obj.getAsJsonArray("elements");
            if (!obj.has("parent")) break;
            model = obj.get("parent").getAsString();
        }
        int tint = name.endsWith("_leaves") ? 0x79ae48 : 0x91bd59;
        var top = face("up",elements,refs,tint);
        var east = face("east",elements,refs,tint);
        var south = face("south",elements,refs,tint);
        Face any = top != null ? top : east != null ? east : south;
        if (any == null) any = texture(resolve("#particle",refs), -1, null);
        if (any == null) any = texture("block/"+name,-1,null);
        if (any == null) return EMPTY;
        return new Faces(top == null ? any : top,east == null ? any : east,south == null ? any : south,
                Objects.requireNonNullElse(face("down",elements,refs,tint),any),
                Objects.requireNonNullElse(face("west",elements,refs,tint),any),
                Objects.requireNonNullElse(face("north",elements,refs,tint),any));
    }

    private static String resolve(String key, Map<String,String> refs) {
        for (int i=0; i<12 && key != null && key.startsWith("#"); i++) key = refs.get(key.substring(1));
        return key;
    }

    private Face face(String direction, JsonArray elements, Map<String,String> refs, int tint) {
        Face result = null;
        if (elements != null) for (var element : elements) {
            var faces = element.getAsJsonObject().getAsJsonObject("faces");
            if (faces == null || !faces.has(direction)) continue;
            var spec = faces.getAsJsonObject(direction);
            String path = resolve(spec.get("texture").getAsString(),refs);
            result = texture(path, spec.has("tintindex") ? tint : -1, result);
        }
        return result;
    }

    private Face texture(String path, int tint, Face under) {
        if (path == null || path.startsWith("#")) return under;
        int[] data = textures.computeIfAbsent(path.replace("minecraft:", ""),this::read);
        boolean blend = path.endsWith("_stained_glass") || path.endsWith("/tinted_glass")
                || path.endsWith("_stained_glass_pane_top") || path.endsWith("/ice")
                || path.endsWith("/slime_block") || path.contains("/honey_block_");
        return data == MISSING ? under : new Face(data,tint,under,path.endsWith("/glass"),blend);
    }

    private int[] read(String path) {
        try (var raw = vanilla.open(Identifier.withDefaultNamespace("textures/"+path+".png"));
             var stream = new MemoryCacheImageInputStream(raw)) {
            var decoder = ImageIO.getImageReadersByFormatName("png").next();
            int[] pixels = new int[341];
            try {
                decoder.setInput(stream);
                var image = decoder.read(0);
                int size = Math.min(image.getWidth(),image.getHeight());
                if (size == 16) image.getRGB(0,0,16,16,pixels,0,16);
                else for (int y=0; y<16; y++)
                    for (int x=0; x<16; x++)
                        pixels[y*16+x] = image.getRGB((2*x+1)*size/32,(2*y+1)*size/32);
            } finally { decoder.dispose(); }
            int offset = 0;
            for (int stride=16; stride>1; stride/=2) {
                int dest = offset + stride*stride;
                for (int y=0; y<stride; y+=2)
                    for (int x=0; x<stride; x+=2) {
                        int a=0,r=0,g=0,b=0;
                        for (int i=0; i<4; i++) {
                            int p = pixels[offset+(y+(i>>1))*stride+x+(i&1)];
                            int w = p>>>24;
                            a+=w; r+=w*((p>>16)&255); g+=w*((p>>8)&255); b+=w*(p&255);
                        }
                        if (a>0) pixels[dest] = (a/4)<<24 | (r/a)<<16 | (g/a)<<8 | b/a;
                        ++dest;
                    }
                offset += stride*stride;
            }
            return pixels;
        } catch (IOException e) { return MISSING; }
    }
}
