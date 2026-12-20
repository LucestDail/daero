package com.daero.client;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** 전국 정류장 CSV(CP949) 읽기 — 옛 변환본과 20261109판(따옴표·쉼표 든 이름) 둘 다, 서울 arsId 0 채우기. */
class TagoStopIndexTest {

    private static final Charset CP949 = Charset.forName("MS949");

    @TempDir
    Path dir;

    private TagoStopIndex load(String csv) throws Exception {
        Path p = dir.resolve("stops.csv");
        Files.writeString(p, csv, CP949);
        TagoStopIndex idx = new TagoStopIndex(p.toString());
        idx.load();
        return idx;
    }

    @Test
    void 옛_형식_따옴표없는_CSV() throws Exception {
        TagoStopIndex idx = load("""
                정류장번호,정류장명,위도,경도,정보수집일,모바일단축번호,도시코드,도시명,관리도시명
                ADB354000001,길안정류장,36.458658,128.891228,2025-10-31,540001,37040,경상북도 안동시,안동BIS
                GGB100000001,종로2가사거리(중),37.5697833,126.9877333,2026-11-09,1001,11,서울특별시,경기BIS
                """);
        assertThat(idx.size()).isEqualTo(2);
        assertThat(idx.nearest(36.458658, 128.891228, 30)).containsExactly("ADB354000001", "37040", "540001");
        assertThat(idx.nearest(37.5697833, 126.9877333, 30)).containsExactly("GGB100000001", "11", "01001");
    }

    @Test
    void 새_형식_따옴표와_이름속_쉼표() throws Exception {
        TagoStopIndex idx = load("""
                "정류장번호","정류장명","위도","경도","정보수집일","모바일단축번호","도시코드","도시명","관리도시명"
                ADB354000318,천전1리,36.53078,128.857621,"2026-11-09","540315","37040",경상북도 안동시,안동BIS
                BSB164670201,"서면,광무교",35.15014631,129.05830804,"2026-11-09","05230","21",부산광역시,부산BIS
                GGB100000002,창경궁.서울대학교병원(중),37.5792333,126.9965667,"2026-11-09","2005","11",서울특별시,경기BIS
                """);
        assertThat(idx.size()).isEqualTo(3);
        // 따옴표가 값에 남지 않는다
        assertThat(idx.nearest(36.53078, 128.857621, 30)).containsExactly("ADB354000318", "37040", "540315");
        // 이름에 쉼표가 있어도 좌표·도시코드 칸이 밀리지 않는다
        assertThat(idx.nearest(35.15014631, 129.05830804, 30)).containsExactly("BSB164670201", "21", "05230");
        // 서울 4자리 번호는 5자리로
        assertThat(idx.nearest(37.5792333, 126.9965667, 30)).containsExactly("GGB100000002", "11", "02005");
    }

    @Test
    void 서울만_숫자_4자리_이하를_5자리로() {
        assertThat(TagoStopIndex.normalizeArsId("11", "2005")).isEqualTo("02005");
        assertThat(TagoStopIndex.normalizeArsId("11", "02005")).isEqualTo("02005");
        assertThat(TagoStopIndex.normalizeArsId("11", "12345")).isEqualTo("12345");
        assertThat(TagoStopIndex.normalizeArsId("11", "")).isEqualTo("");
        assertThat(TagoStopIndex.normalizeArsId("11", "AB12")).isEqualTo("AB12");
        assertThat(TagoStopIndex.normalizeArsId("21", "5230")).isEqualTo("5230"); // 부산 등은 그대로
    }
}
