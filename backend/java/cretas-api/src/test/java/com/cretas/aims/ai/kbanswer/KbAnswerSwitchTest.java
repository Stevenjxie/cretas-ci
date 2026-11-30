package com.cretas.aims.ai.kbanswer;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("ai.llm-path.kb 开关: 默认值 / 认不出按 off / 坏配置保留上一份好配置 / 文件删除回默认")
class KbAnswerSwitchTest {

    private static int bump = 0;

    private static void write(Path file, String content) throws IOException {
        Files.writeString(file, content);
        Files.setLastModifiedTime(file, FileTime.fromMillis(System.currentTimeMillis() + 10_000L * (++bump)));
    }

    @Test
    @DisplayName("属性值 shadow/ON 照用; 认不出 -> off; 属性为空 -> off (缺省 off)")
    void propertyDefaults() {
        assertThat(new KbAnswerSwitch("shadow", "").mode("F006", "stream")).isEqualTo(KbAnswerMode.SHADOW);
        assertThat(new KbAnswerSwitch("", "").mode("F006", "stream")).as("缺省 off").isEqualTo(KbAnswerMode.OFF);
        assertThat(new KbAnswerSwitch("ON", "").mode("F006", "stream")).isEqualTo(KbAnswerMode.ON);
        assertThat(new KbAnswerSwitch("enabled", "").mode("F006", "stream")).as("认不出的值按 off").isEqualTo(KbAnswerMode.OFF);
    }

    @Test
    @DisplayName("发货配置: application.properties 里 ai.llm-path.kb=off, 注解缺省也是 off")
    void shippedDefaultIsOff() throws Exception {
        java.util.Properties props = new java.util.Properties();
        try (java.io.InputStream in = getClass().getClassLoader().getResourceAsStream("application.properties")) {
            assertThat(in).as("application.properties on classpath").isNotNull();
            props.load(new java.io.InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8));
        }
        assertThat(props.getProperty("ai.llm-path.kb")).isEqualTo("off");
        org.springframework.beans.factory.annotation.Value v = KbAnswerSwitch.class.getConstructor(String.class, String.class)
                .getParameters()[0].getAnnotation(org.springframework.beans.factory.annotation.Value.class);
        assertThat(v.value()).isEqualTo("${ai.llm-path.kb:off}");
    }

    @Test
    @DisplayName("文件里认不出的值 (工厂 / 入口 / 全局) 都按 off, 不当成 on 也不回落到更宽的上一级")
    void unrecognisedValuesInTheFileMeanOff(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("p.json");
        write(file, "{\"kb\":{\"default\":\"on\",\"factories\":{\"F006\":{\"default\":\"yes\"},"
                + "\"F007\":{\"stream\":\"maybe\"}}}}");
        KbAnswerSwitch sw = new KbAnswerSwitch("shadow", file.toString());
        assertThat(sw.mode("F006", "stream")).isEqualTo(KbAnswerMode.OFF);
        assertThat(sw.mode("F007", "stream")).isEqualTo(KbAnswerMode.OFF);
        assertThat(sw.mode("F007", "execute")).as("阴性对照: 同厂另一入口不受影响, 取全局 on").isEqualTo(KbAnswerMode.ON);
        assertThat(sw.mode("F008", "stream")).isEqualTo(KbAnswerMode.ON);
    }

    @Test
    @DisplayName("坏 JSON: 保留上一份好配置; 修好后恢复热更新; 首次就是坏的 -> 属性默认")
    void badJsonKeepsPreviousGoodConfig(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("p.json");
        write(file, "{\"kb\":{\"default\":\"on\"}}");
        KbAnswerSwitch sw = new KbAnswerSwitch("shadow", file.toString());
        assertThat(sw.mode("F006", "stream")).isEqualTo(KbAnswerMode.ON);

        write(file, "{\"kb\": {oops");
        assertThat(sw.mode("F006", "stream")).as("坏文件不改变上一份好配置").isEqualTo(KbAnswerMode.ON);
        assertThat(sw.mode("F006", "stream")).as("同一份坏文件再读仍是上一份好配置").isEqualTo(KbAnswerMode.ON);

        write(file, "{\"kb\":{\"default\":\"off\"}}");
        assertThat(sw.mode("F006", "stream")).as("修好后立即生效").isEqualTo(KbAnswerMode.OFF);

        Path bootBad = dir.resolve("boot.json");
        write(bootBad, "not json");
        assertThat(new KbAnswerSwitch("shadow", bootBad.toString()).mode("F006", "stream"))
                .as("首次就坏: 用属性默认").isEqualTo(KbAnswerMode.SHADOW);
    }

    @Test
    @DisplayName("配置文件被删: 回到属性默认")
    void deletedFileFallsBackToProperty(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("p.json");
        write(file, "{\"kb\":{\"default\":\"off\"}}");
        KbAnswerSwitch sw = new KbAnswerSwitch("shadow", file.toString());
        assertThat(sw.mode("F006", "stream")).isEqualTo(KbAnswerMode.OFF);
        Files.delete(file);
        assertThat(sw.mode("F006", "stream")).isEqualTo(KbAnswerMode.SHADOW);
    }
}
