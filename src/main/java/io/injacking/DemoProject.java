package io.injacking;

import java.io.IOException;
import java.nio.file.*;

public final class DemoProject {
    private static Path directory;
    private DemoProject() {}
    public static synchronized Path create() throws IOException {
        if (directory != null && Files.isDirectory(directory)) return directory;
        directory = Files.createTempDirectory("injacking-demo-");
        directory.toFile().deleteOnExit();
        for (String name : new String[]{"ProductSearchRepository.java", "ProductListRepository.java", "ProductMapper.xml"}) {
            try (var input = DemoProject.class.getResourceAsStream("/demo/" + name)) {
                if (input == null) throw new IOException("데모 리소스를 찾을 수 없습니다: " + name);
                Path target = directory.resolve(name);
                Files.copy(input, target, StandardCopyOption.REPLACE_EXISTING);
                target.toFile().deleteOnExit();
            }
        }
        return directory;
    }
}
