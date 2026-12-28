package plus;

import java.nio.file.Files;
import java.nio.file.Path;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.fabricmc.loader.api.FabricLoader;

public final class Boot {
    static final Path FILE = FabricLoader.getInstance().getConfigDir().resolve("litematica_plus.json");
    public static final boolean WORLD = enabled();
    private static boolean enabled() {
        if (!Files.exists(FILE)) return true;
        try (var in = Files.newBufferedReader(FILE)) {
            JsonObject data = JsonParser.parseReader(in).getAsJsonObject().getAsJsonObject("Plus");
            return data == null || !data.has("replaceWorld") || data.get("replaceWorld").getAsBoolean();
        } catch (Exception e) {
            System.err.println("[Litematica Plus] Invalid config: " + e);
            return false;
        }
    }
}
