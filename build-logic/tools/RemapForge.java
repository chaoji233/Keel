import net.fabricmc.mappingio.MappingReader;
import net.fabricmc.mappingio.tree.MemoryMappingTree;
import net.fabricmc.tinyremapper.IMappingProvider.Member;
import net.fabricmc.tinyremapper.OutputConsumerPath;
import net.fabricmc.tinyremapper.TinyRemapper;
import net.fabricmc.tinyremapper.extension.mixin.MixinExtension;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.FileSystems;

/** Join Mojang and MCP member names on their common obfuscated owner, name and descriptor. */
public final class RemapForge {
    public static void main(String[] args) throws Exception {
        var input = Path.of(args[0]);
        var output = Path.of(args[1]);
        var official = new MemoryMappingTree();
        var mcp = new MemoryMappingTree();
        MappingReader.read(Path.of(args[2]), official);
        try (var zip = FileSystems.newFileSystem(Path.of(args[3]))) {
            MappingReader.read(zip.getPath("/config/joined.tsrg"), mcp);
        }
        int named = official.getNamespaceId("named");
        int srg = mcp.getNamespaceId("srg");
        if (named < 0 || srg < 0 || !official.getSrcNamespace().equals("official")) {
            throw new IllegalArgumentException("Unexpected Loom or MCP mapping namespaces");
        }
        var remapper = TinyRemapper.newRemapper().withMappings(out -> {
            for (var cls : official.getClasses()) {
                var target = mcp.getClass(cls.getSrcName());
                if (target == null || cls.getName(named) == null) continue;
                String owner = cls.getName(named);
                for (var field : cls.getFields()) {
                    var mapped = target.getField(field.getSrcName(), null);
                    if (mapped != null && field.getName(named) != null) {
                        out.acceptField(new Member(owner, field.getName(named), field.getDesc(named)), mapped.getName(srg));
                    }
                }
                // Loom omits identity mappings such as CycleButton.OnValueChange.onValueChange.
                // MCP still renames those methods, including the SAM name at lambda call sites.
                for (var mapped : target.getMethods()) {
                    String source = mapped.getSrcName();
                    if (source.startsWith("<") || mapped.getName(srg) == null) continue;
                    String desc = mapped.getSrcDesc();
                    var method = cls.getMethod(source, desc);
                    String name = method == null || method.getName(named) == null ? source : method.getName(named);
                    out.acceptMethod(new Member(owner, name, official.mapDesc(desc, named)), mapped.getName(srg));
                }
            }
        }).extension(new MixinExtension()).build();
        Files.createDirectories(output.getParent());
        Files.deleteIfExists(output);
        try (var jar = new OutputConsumerPath.Builder(output).build()) {
            jar.addNonClassFiles(input);
            remapper.readClassPath(Path.of(args[4]));
            remapper.readInputs(input);
            remapper.apply(jar);
        } finally {
            remapper.finish();
        }
    }
}
