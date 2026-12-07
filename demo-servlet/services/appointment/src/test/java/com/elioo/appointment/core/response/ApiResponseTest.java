package com.elioo.appointment.core.response;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import com.elioo.appointment.core.filters.MDCKeys;

/** The envelope (GUIDE §8). Ships with the kit so a new project's coverage is real on day one. */
@DisplayName("ApiResponse")
class ApiResponseTest {

    @Nested
    @DisplayName("success")
    class Success {

        @Test
        @DisplayName("ok() carries the data, status 200 and meta")
        void okCarriesDataAndMeta() {
            ApiResponse<String> response = ApiResponse.ok("x", "m");

            assertThat(response.isSuccess()).isTrue();
            assertThat(response.getStatus()).isEqualTo(200);
            assertThat(response.getData()).isEqualTo("x");
            assertThat(response).extracting("message").isEqualTo("m");
            assertThat(response.getMeta()).isNotNull();
            assertThat(response.getError()).isNull();
        }

        @Test
        @DisplayName("created() is status 201")
        void createdIs201() {
            assertThat(ApiResponse.created("x", "m").getStatus()).isEqualTo(201);
        }

        @Test
        @DisplayName("ok() with pagination puts it in meta")
        void okWithPagination() {
            ApiResponse<String> response = ApiResponse.ok("x", "m", PaginationMeta.single(3));

            assertThat(response.getMeta().getPagination().getTotalElements()).isEqualTo(3);
        }
    }

    @Nested
    @DisplayName("failure")
    class Failure {

        @Test
        @DisplayName("error() takes the problem's status and carries no data")
        void errorCarriesTheProblemsStatus() {
            ProblemDetail problem = ProblemDetail.builder().status(404).code("NOT_FOUND").build();

            ApiResponse<Void> response = ApiResponse.error(problem);

            assertThat(response.isSuccess()).isFalse();
            assertThat(response.getStatus()).isEqualTo(404);
            assertThat(response.getError().getCode()).isEqualTo("NOT_FOUND");
            assertThat(response.getData()).isNull();
        }
    }

    @Nested
    @DisplayName("meta")
    class Meta {

        @AfterEach
        void clearMdc() {
            MDC.clear();
        }

        @Test
        @DisplayName("requestId is the request's Trace-Id, the value of the Trace-Id response header, even with no span (P42)")
        void requestIdIsTheTraceId() {
            String traceId = "4bf92f3577b34da6a3ce929d0e0e4736";
            MDC.put(MDCKeys.REQUEST_TRACE_ID, traceId);

            assertThat(ApiMeta.now().getRequestId()).isEqualTo(traceId);
        }

        @Test
        @DisplayName("outside a request, requestId is a new id of the same form: 32 lowercase hex")
        void requestIdOutsideARequest() {
            assertThat(ApiMeta.now().getRequestId()).matches("[0-9a-f]{32}");
        }
    }
}
