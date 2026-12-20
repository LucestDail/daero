package com.daero.deploy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * deploy/backup-snapshot.sh — cp -p 로 사본들의 수정시각이 같아도 새 사본이 남고 가장 옛것이 지워지는지.
 * (전에는 ls -t 동률 → 이름순이 되어 방금 만든 사본이 바로 지워졌다.) bash 가 있을 때만 돈다.
 */
class BackupScriptTest {

    @TempDir
    Path tmp;

    @Test
    void 새_사본은_남고_옛_사본부터_지운다() throws Exception {
        Path script = Paths.get("..", "deploy", "backup-snapshot.sh").toAbsolutePath().normalize();
        assumeTrue(Files.exists(script) && new File("/bin/bash").canExecute(), "bash·스크립트 없음");

        Path data = Files.createDirectories(tmp.resolve("data"));
        Path dest = Files.createDirectories(tmp.resolve("backup"));
        FileTime old = FileTime.from(Instant.parse("2025-07-15T00:00:00Z"));
        for (String f : List.of("timetable.bin", "bus_stops.csv")) {
            Files.writeString(data.resolve(f), f);
            Files.setLastModifiedTime(data.resolve(f), old);
        }
        for (String st : List.of("20250720-040000", "20250810-040000", "20250817-040000")) {
            Path a = Files.writeString(dest.resolve("timetable." + st + ".bak"), "x");
            Path b = Files.writeString(dest.resolve("bus_stops.csv." + st + ".bak"), "x");
            Files.setLastModifiedTime(a, old);
            Files.setLastModifiedTime(b, old);
        }

        ProcessBuilder pb = new ProcessBuilder("/bin/bash", script.toString()).redirectErrorStream(true);
        pb.environment().put("DAERO_DATA", data.toString());
        pb.environment().put("DAERO_BACKUP", dest.toString());
        pb.environment().put("DAERO_BACKUP_KEEP", "3");
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes());
        assertThat(p.waitFor()).as(out).isZero();

        List<String> names;
        try (Stream<Path> s = Files.list(dest)) { names = s.map(x -> x.getFileName().toString()).sorted().toList(); }
        assertThat(names).hasSize(6);
        assertThat(names).noneMatch(n -> n.contains("20250720"));             // 가장 옛것은 지워짐
        assertThat(names.stream().filter(n -> n.startsWith("timetable.")).count()).isEqualTo(3);
        assertThat(names).anyMatch(n -> n.startsWith("timetable.") && !n.contains("2025"));  // 새 사본 남음
        assertThat(names).anyMatch(n -> n.startsWith("bus_stops.csv.") && !n.contains("2025"));
    }
}
