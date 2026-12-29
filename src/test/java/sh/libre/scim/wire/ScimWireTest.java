package sh.libre.scim.wire;

import static org.assertj.core.api.Assertions.assertThat;

import de.captaingoldfish.scim.sdk.common.constants.enums.PatchOp;
import de.captaingoldfish.scim.sdk.common.request.BulkRequest;
import de.captaingoldfish.scim.sdk.common.request.PatchOpRequest;
import de.captaingoldfish.scim.sdk.common.request.PatchRequestOperation;
import de.captaingoldfish.scim.sdk.common.resources.User;
import de.captaingoldfish.scim.sdk.common.response.ListResponse;
import de.captaingoldfish.scim.sdk.common.utils.JsonHelper;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ScimWireTest {

    private static final String USER_JSON =
        "{\"schemas\":[\"urn:ietf:params:scim:schemas:core:2.0:User\"],\"id\":\"r1\",\"userName\":\"alice\"}";

    private static User alice() {
        return User.builder().userName("alice").build();
    }

    @Test
    void requestsUseTheSdkPaths() {
        var patch = new PatchOpRequest(List.of(PatchRequestOperation.builder()
            .op(PatchOp.REPLACE).path("active").valueNode(JsonHelper.readJsonDocument("false")).build()));

        assertThat(ScimWire.create("Users", alice()))
            .extracting(WireRequest::op, WireRequest::path).containsExactly(WireOp.CREATE, "/Users");
        assertThat(ScimWire.replace("Users", "r1", alice()).path()).isEqualTo("/Users/r1");
        assertThat(ScimWire.patch("Groups", "g1", patch).path()).isEqualTo("/Groups/g1");
        assertThat(ScimWire.delete("Users", "r1"))
            .extracting(WireRequest::path, WireRequest::body).containsExactly("/Users/r1", null);
        assertThat(ScimWire.get("Users", "r1").path()).isEqualTo("/Users/r1");
        assertThat(ScimWire.list("Users", 101, 100, true).path())
            .isEqualTo("/Users?startIndex=101&count=100&sortBy=id&sortOrder=ascending");
        assertThat(ScimWire.list("Users", 101, 100).path()).isEqualTo("/Users?startIndex=101&count=100");
        assertThat(ScimWire.bulk(BulkRequest.builder().build()).path()).isEqualTo("/Bulk");
    }

    @Test
    void aFindQuotesEscapesAndEncodesTheFilterValue() {
        var request = ScimWire.find("Users", "userName", "a \"b\" \\c", 2);

        assertThat(request.op()).isEqualTo(WireOp.LIST);
        // userName eq "a \"b\" \\c"
        assertThat(request.path()).isEqualTo(
            "/Users?filter=userName%20eq%20%22a%20%5C%22b%5C%22%20%5C%5Cc%22&count=2");
    }

    @Test
    void bodiesAreTheResourceJson() {
        var body = JsonHelper.readJsonDocument(ScimWire.create("Users", alice()).body(), User.class);
        assertThat(body.getUserName()).contains("alice");
    }

    @Test
    void anExpectedStatusParsesTheResource() {
        var result = ScimWire.parse(ScimWire.create("Users", alice()), new WireResponse(201, USER_JSON), User.class);

        assertThat(result).isInstanceOf(WireResult.Ok.class);
        assertThat(((WireResult.Ok<User>) result).resource().getId()).contains("r1");
    }

    /** The SDK's success rules: a create needs 201, a replace needs 200, a patch takes 200 or 204. */
    @ParameterizedTest
    @CsvSource({
        "CREATE, 201, true", "CREATE, 200, false",
        "REPLACE, 200, true", "REPLACE, 204, false",
        "PATCH, 200, true", "PATCH, 204, true",
        "DELETE, 204, true", "DELETE, 200, false",
        "GET, 200, true", "LIST, 200, true", "BULK, 200, true", "BULK, 201, false"})
    void successFollowsTheSdkStatuses(WireOp op, int status, boolean ok) {
        var result = ScimWire.parse(new WireRequest(op, "/Users", null), new WireResponse(status, null), User.class);

        assertThat(result instanceof WireResult.Ok).isEqualTo(ok);
        assertThat(result.status()).isEqualTo(status);
    }

    @Test
    void anUnexpectedStatusKeepsTheScimError() {
        String error = "{\"schemas\":[\"urn:ietf:params:scim:api:messages:2.0:Error\"],"
            + "\"status\":\"409\",\"scimType\":\"uniqueness\",\"detail\":\"userName taken\"}";

        var result = ScimWire.parse(ScimWire.create("Users", alice()), new WireResponse(409, error), User.class);

        var rejected = (WireResult.Rejected<User>) result;
        assertThat(rejected.error().getDetail()).contains("userName taken");
        assertThat(rejected.body()).isEqualTo(error);
    }

    @Test
    void aNonJsonErrorKeepsTheBodyWithoutAnError() {
        var result = ScimWire.parse(ScimWire.get("Users", "r1"),
            new WireResponse(502, "<html>bad gateway</html>"), User.class);

        var rejected = (WireResult.Rejected<User>) result;
        assertThat(rejected.error()).isNull();
        assertThat(rejected.body()).contains("bad gateway");
    }

    @Test
    void anExpectedStatusWithANonJsonBodyIsInvalid() {
        var result = ScimWire.parse(ScimWire.create("Users", alice()), new WireResponse(201, "created"), User.class);

        assertThat(result).isInstanceOf(WireResult.Invalid.class);
    }

    @Test
    void aBlankBodyCountsAsNoBody() {
        var result = ScimWire.parse(ScimWire.patch("Users", "r1", new PatchOpRequest()),
            new WireResponse(200, "  "), User.class);

        assertThat(((WireResult.Ok<User>) result).resource()).isNull();
    }

    @Test
    void aListPageParsesItsResourcesAndPointsToTheNextPage() {
        String page = "{\"schemas\":[\"urn:ietf:params:scim:api:messages:2.0:ListResponse\"],"
            + "\"totalResults\":3,\"startIndex\":1,\"itemsPerPage\":2,\"Resources\":[" + USER_JSON + ","
            + USER_JSON.replace("r1", "r2").replace("alice", "bob") + "]}";

        var result = ScimWire.parseList(ScimWire.list("Users", 1, 2), new WireResponse(200, page), User.class);

        ListResponse<User> list = ((WireResult.Ok<ListResponse<User>>) result).resource();
        assertThat(list.getListedResources()).extracting(u -> u.getUserName().orElseThrow())
            .containsExactly("alice", "bob");
        assertThat(ScimWire.nextStartIndex(1, list)).hasValue(3);
    }

    @Test
    void theLastPageAndAnEmptyPageEndTheList() {
        var last = new ListResponse<>(User.class);
        last.setAll(JsonHelper.readJsonDocument("{\"totalResults\":3,\"Resources\":[" + USER_JSON + "]}",
            com.fasterxml.jackson.databind.node.ObjectNode.class));
        var empty = new ListResponse<>(User.class);
        empty.setAll(JsonHelper.readJsonDocument("{\"totalResults\":10,\"Resources\":[]}",
            com.fasterxml.jackson.databind.node.ObjectNode.class));

        assertThat(ScimWire.nextStartIndex(3, last)).isEmpty();
        assertThat(ScimWire.nextStartIndex(1, empty)).isEmpty();
    }
}
