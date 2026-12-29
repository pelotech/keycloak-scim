package sh.libre.scim.core;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Pins the wire shape of the bulk-create request, with no HTTP and no
 * Keycloak. The expected body is the one the SCIM SDK's BulkBuilder sent
 * before this plugin built it itself. The re-fetch / apply / filter /
 * mapping-save path needs a live session and is covered by
 * {@code ScimBulkUserCreateIT}.
 */
class ScimClientBulkTest {

    @Test
    void buildsOneBulkRequestWithPostOpPerUser() throws Exception {
        String body = ScimBulkOps.assembleBulkCreate(List.of(
            new String[]{"kc-1", "{\"userName\":\"a\"}"},
            new String[]{"kc-2", "{\"userName\":\"b\"}"})).toString();

        var mapper = new ObjectMapper();
        assertThat(mapper.readTree(body)).isEqualTo(mapper.readTree("""
            {"schemas":["urn:ietf:params:scim:api:messages:2.0:BulkRequest"],
             "Operations":[
               {"method":"POST","bulkId":"kc-1","path":"/Users","data":{"userName":"a"}},
               {"method":"POST","bulkId":"kc-2","path":"/Users","data":{"userName":"b"}}]}"""));
    }
}
