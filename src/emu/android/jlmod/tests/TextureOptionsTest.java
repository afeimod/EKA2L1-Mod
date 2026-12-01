import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import javax.microedition.lcdui.TextureOptions;

public final class TextureOptionsTest {
    private static int checks;
    private static void check(boolean value) {
        if (!value) throw new AssertionError("Check " + (checks + 1));
        checks++;
    }
    public static void main(String[] args) throws Exception {
        Path temp = Files.createTempDirectory("eka-texture-options-");
        try {
            File work = temp.toFile();
            TextureOptions a = TextureOptions.load(work, "game/A");
            TextureOptions b = TextureOptions.load(work, "game?A");
            check(!a.isDumpEnabled() && !a.isReplaceEnabled());
            check(!a.getDumpPath().equals(b.getDumpPath()));
            check(!new File(a.getDumpPath()).exists());
            a = a.save(true, false);
            TextureOptions read = TextureOptions.load(work, "game/A");
            check(read.isDumpEnabled() && !read.isReplaceEnabled());
            check(!TextureOptions.load(work, "game?A").isDumpEnabled());
            b = b.save(false, true);
            check(TextureOptions.load(work, "game?A").isReplaceEnabled());
            check(!TextureOptions.load(work, "game/A").isReplaceEnabled());
            a = a.save(false, true);
            check(!TextureOptions.load(work, "game/A").isDumpEnabled());
            check(TextureOptions.load(work, "game/A").isReplaceEnabled());
            check(b.isReplaceEnabled() && !b.isDumpEnabled());
            TextureOptions traversal = TextureOptions.load(work, "../../evil");
            check(new File(traversal.getDumpPath()).getCanonicalPath()
                    .startsWith(new File(work, "textures").getCanonicalPath() + File.separator));
            check(!TextureOptions.load(null, "game").isDumpEnabled());
            try {
                TextureOptions.load(null, "game").save(true, true);
                throw new AssertionError("Null root accepted");
            } catch (IOException expected) { checks++; }
            Path blocked = Files.createFile(temp.resolve("blocked"));
            TextureOptions invalid = TextureOptions.load(blocked.toFile(), "game");
            try {
                invalid.save(true, true);
                throw new AssertionError("Invalid directory accepted");
            } catch (IOException expected) { checks++; }
            check(!invalid.isDumpEnabled() && !invalid.isReplaceEnabled());
            System.out.println("TextureOptionsTest: " + checks + " checks passed");
        } finally {
            try (java.util.stream.Stream<Path> paths = Files.walk(temp)) {
                for (Path path : (Iterable<Path>) paths.sorted(Comparator.reverseOrder())::iterator)
                    Files.delete(path);
            }
        }
    }
}
