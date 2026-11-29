package com.elioo.appointment.core.response;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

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
}
