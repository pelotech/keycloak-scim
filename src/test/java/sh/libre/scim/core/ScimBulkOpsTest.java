package sh.libre.scim.core;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class ScimBulkOpsTest {

    @Test
    void theIdIsTheLastSegmentOfTheLocation() {
        assertThat(ScimBulkOps.idFromLocation("https://scim.example/t1/v2/Users/0e5d")).contains("0e5d");
        assertThat(ScimBulkOps.idFromLocation("https://scim.example/Users/0e5d/")).contains("0e5d");
        assertThat(ScimBulkOps.idFromLocation("https://scim.example/Users/0e5d?x=1")).contains("0e5d");
        assertThat(ScimBulkOps.idFromLocation("/Users/0e5d")).contains("0e5d");
    }

    @Test
    void aLocationWithoutAPathGivesNoId() {
        assertThat(ScimBulkOps.idFromLocation("")).isEmpty();
        assertThat(ScimBulkOps.idFromLocation("0e5d")).isEmpty();
    }
}
