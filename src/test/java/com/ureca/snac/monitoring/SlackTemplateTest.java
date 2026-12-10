package com.ureca.snac.monitoring;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.utility.DockerImageName;
import org.yaml.snakeyaml.Yaml;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("Alertmanager Slack 제목·본문 템플릿 테스트")
class SlackTemplateTest {

    private static final String DB_RESOLVED_SUMMARY = "DB 커넥션 대기 초과가 1분 동안 없어 알림을 끕니다";

    // amtool만 쓰므로 Alertmanager는 띄우지 않고 컨테이너만 살려 둔다
    private static final GenericContainer<?> alertmanager =
            new GenericContainer<>(DockerImageName.parse("prom/alertmanager:v0.34.2"))
                    .withCreateContainerCmdModifier(cmd -> cmd.withEntrypoint("sleep"))
                    .withCommand("3600")
                    // amtool은 템플릿 파일 경로를 꼭 요구해서 빈 파일을 넘긴다
                    .withCopyToContainer(Transferable.of(""), "/am/empty.tmpl");

    @BeforeAll
    static void start() {
        alertmanager.start();
    }

    @AfterAll
    static void stop() {
        alertmanager.stop();
    }

    @Test
    @DisplayName("울림이면 규칙의 요약과 설명을 그대로 쓴다")
    void firing() throws Exception {
        // given
        String alert = """
                {"status":"firing","commonAnnotations":{
                  "summary":"DB 커넥션을 얻지 못해 요청이 실패하고 있습니다(최근 1분 약 29건)",
                  "description":"커넥션 대기 시간을 넘겨 실패한 요청이 있습니다.",
                  "resolved_summary":"%s"}}
                """.formatted(DB_RESOLVED_SUMMARY);

        // when
        String title = render(alert, "title");
        String text = render(alert, "text");

        // then
        assertThat(title).isEqualTo("DB 커넥션을 얻지 못해 요청이 실패하고 있습니다(최근 1분 약 29건)");
        assertThat(text).isEqualTo("커넥션 대기 시간을 넘겨 실패한 요청이 있습니다.");
    }

    @Test
    @DisplayName("해제면 [해제]와 규칙의 해제 문구를 쓰고 본문은 비운다")
    void resolved() throws Exception {
        // given
        String alert = """
                {"status":"resolved","commonAnnotations":{
                  "summary":"DB 커넥션을 얻지 못해 요청이 실패하고 있습니다(최근 1분 약 2건)",
                  "description":"커넥션 대기 시간을 넘겨 실패한 요청이 있습니다.",
                  "resolved_summary":"%s"}}
                """.formatted(DB_RESOLVED_SUMMARY);

        // when
        String title = render(alert, "title");
        String text = render(alert, "text");

        // then
        assertThat(title).isEqualTo("[해제] " + DB_RESOLVED_SUMMARY);
        assertThat(text).isEmpty();
    }

    @Test
    @DisplayName("해제 문구가 없는 규칙은 해제 때 원래 문구에 [해제]만 붙인다")
    void resolvedWithoutResolvedSummary() throws Exception {
        // given
        String alert = """
                {"status":"resolved","commonAnnotations":{
                  "summary":"충전 결제가 55m 1s째 확정되지 못하고 있습니다",
                  "description":"대사가 토스 상태로 확정하지 못한 결제가 있습니다."}}
                """;

        // when
        String title = render(alert, "title");
        String text = render(alert, "text");

        // then
        assertThat(title).isEqualTo("[해제] 충전 결제가 55m 1s째 확정되지 못하고 있습니다");
        assertThat(text).isEqualTo("대사가 토스 상태로 확정하지 못한 결제가 있습니다.");
    }

    // 시험이 실제 설정의 식을 렌더하도록 alertmanager.yml에서 꺼낸다
    private String render(String alert, String field) throws Exception {
        alertmanager.copyFileToContainer(Transferable.of(alert), "/am/alert.json");
        ExecResult result = alertmanager.execInContainer("amtool", "template", "render",
                "--template.glob=/am/empty.tmpl",
                "--template.data=/am/alert.json",
                "--template.text=" + slackConfig().get(field));
        assertThat(result.getExitCode()).as(result.getStderr()).isZero();
        return result.getStdout().stripTrailing();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> slackConfig() throws Exception {
        Map<String, Object> config = new Yaml().load(Files.readString(Path.of("monitoring/alertmanager/alertmanager.yml")));
        Map<String, Object> receiver = ((List<Map<String, Object>>) config.get("receivers")).get(0);
        return ((List<Map<String, Object>>) receiver.get("slack_configs")).get(0);
    }
}
