package com.prabhakar.demobackend;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class DemoControllerTest {

    private final DemoController controller = new DemoController(8082);

    @Test
    void helloReportsWhichInstanceAnswered() {
        assertThat(controller.hello()).containsEntry("backendId", "backend-8082").containsEntry("port", 8082);
    }

    @Test
    void failWithRateOneAlwaysFailsAndRateZeroNeverFails() {
        for (int i = 0; i < 20; i++) {
            assertThat(controller.fail(1.0).getStatusCode().value()).isEqualTo(500);
            assertThat(controller.fail(0.0).getStatusCode().value()).isEqualTo(200);
        }
    }

    @Test
    void echoReturnsTheBody() {
        assertThat(controller.echo("hi")).containsEntry("received", "hi");
    }
}
