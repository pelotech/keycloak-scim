package sh.libre.scim.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

import de.captaingoldfish.scim.sdk.common.resources.User;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.keycloak.common.util.MultivaluedHashMap;
import org.keycloak.component.ComponentModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.storage.user.SynchronizationResult;
import sh.libre.scim.core.exceptions.InvalidResponseFromScimEndpointException;
import sh.libre.scim.wire.WireResponse;

/** The sync import reads the remote list one page at a time. */
class ScimClientListImportTest {

    interface TestModel extends org.keycloak.models.RoleMapperModel {}

    private static final Pattern PAGE =
        Pattern.compile("/Users\\?startIndex=(\\d+)&count=(\\d+)(&sortBy=id&sortOrder=ascending)?");

    /** A remote /Users list that sends at most {@code cap} resources per page. */
    private static final class FakeServer {
        final List<String> ids = new ArrayList<>();
        final List<Long> startIndexes = new ArrayList<>();
        final List<Boolean> sorted = new ArrayList<>();
        final int cap;
        /** The answer to GET /ServiceProviderConfig. */
        WireResponse serviceProviderConfig = new WireResponse(404, "");

        FakeServer(int users, int cap) {
            for (int i = 0; i < users; i++) {
                ids.add("u" + i);
            }
            this.cap = cap;
        }

        WireResponse page(String path) {
            var m = PAGE.matcher(path);
            assertThat(m.matches()).as(path).isTrue();
            int start = Integer.parseInt(m.group(1));
            int count = Math.min(Integer.parseInt(m.group(2)), cap);
            startIndexes.add((long) start);
            sorted.add(m.group(3) != null);
            var page = ids.subList(Math.min(start - 1, ids.size()), Math.min(start - 1 + count, ids.size()));
            var resources = new StringBuilder();
            for (var id : page) {
                if (resources.length() > 0) {
                    resources.append(',');
                }
                resources.append("{\"schemas\":[\"urn:ietf:params:scim:schemas:core:2.0:User\"],\"id\":\"")
                    .append(id).append("\"}");
            }
            return new WireResponse(200, "{\"schemas\":[\"urn:ietf:params:scim:api:messages:2.0:ListResponse\"],"
                + "\"totalResults\":" + ids.size() + ",\"startIndex\":" + start
                + ",\"itemsPerPage\":" + page.size() + ",\"Resources\":[" + resources + "]}");
        }
    }

    private final List<String> imported = new ArrayList<>();

    @BeforeEach
    @AfterEach
    void resetTheCache() {
        // All tests use one component id, and the cache is node-wide.
        ServerCapabilities.resetForTests();
    }

    @SuppressWarnings("unchecked")
    private ScimClient client(FakeServer server, Predicate<List<User>> importPage) {
        return client(server, importPage, null);
    }

    @SuppressWarnings("unchecked")
    private ScimClient client(FakeServer server, Predicate<List<User>> importPage, String pageSize) {
        var model = new ComponentModel();
        var config = new MultivaluedHashMap<String, String>();
        config.putSingle("auth-method", "none");
        config.putSingle("endpoint", "https://scim.example/scim/v2");
        config.putSingle("content-type", "application/scim+json");
        if (pageSize != null) {
            config.putSingle("sync-import-page-size", pageSize);
        }
        model.setConfig(config);
        model.setId("comp-list");
        var client = spy(new ScimClient(model, mock(KeycloakSession.class)));
        client.transport = (request, timeouts) -> request.path().equals("/ServiceProviderConfig")
            ? server.serviceProviderConfig : server.page(request.path());
        doAnswer(inv -> {
            List<User> page = inv.getArgument(1);
            page.forEach(u -> imported.add(u.getId().orElseThrow()));
            return importPage.test(page);
        }).when(client).importListed(any(), anyList(), any(), any());
        return client;
    }

    @SuppressWarnings("unchecked")
    private static AdapterFactory<TestModel, User, Adapter<TestModel, User>> factory() {
        Adapter<TestModel, User> adapter = mock(Adapter.class);
        when(adapter.getType()).thenReturn("User");
        when(adapter.getSCIMEndpoint()).thenReturn("Users");
        when(adapter.getResourceClass()).thenReturn(User.class);
        return (session, componentId) -> adapter;
    }

    @Test
    void aServerThatSortsGetsSortedPages() {
        var server = new FakeServer(150, Integer.MAX_VALUE);
        server.serviceProviderConfig = new WireResponse(200, "{\"sort\":{\"supported\":true}}");

        client(server, page -> true).importResources(factory(), new SynchronizationResult());

        assertThat(server.sorted).containsExactly(true, true);
        assertThat(imported).hasSize(150);
    }

    @Test
    void aServerThatDoesNotSayItSortsGetsNoSortBy() {
        var server = new FakeServer(150, Integer.MAX_VALUE);

        client(server, page -> true).importResources(factory(), new SynchronizationResult());

        assertThat(server.sorted).containsOnly(false);
    }

    @Test
    void importsEveryPage() {
        var server = new FakeServer(250, Integer.MAX_VALUE);

        client(server, page -> true).importResources(factory(), new SynchronizationResult());

        assertThat(server.startIndexes).containsExactly(1L, 101L, 201L);
        assertThat(imported).containsExactlyElementsOf(server.ids);
    }

    @Test
    void aServerThatSendsSmallerPagesIsReadFromWhereItStopped() {
        var server = new FakeServer(120, 50);

        client(server, page -> true).importResources(factory(), new SynchronizationResult());

        assertThat(server.startIndexes).containsExactly(1L, 51L, 101L);
        assertThat(imported).containsExactlyElementsOf(server.ids);
    }

    @Test
    void theImportPageSizeSettingSetsTheCount() {
        var server = new FakeServer(25, Integer.MAX_VALUE);

        client(server, page -> true, "10").importResources(factory(), new SynchronizationResult());

        assertThat(server.startIndexes).containsExactly(1L, 11L, 21L);
        assertThat(imported).containsExactlyElementsOf(server.ids);
    }

    @Test
    void remoteDeletesDoNotSkipResources() {
        var server = new FakeServer(250, Integer.MAX_VALUE);
        var all = List.copyOf(server.ids);
        var result = new SynchronizationResult();

        // DELETE_REMOTE on every other resource: the server drops it, and
        // the resources after it move up.
        client(server, page -> {
            for (int i = 0; i < page.size(); i += 2) {
                server.ids.remove(page.get(i).getId().orElseThrow());
                result.increaseRemoved();
            }
            return true;
        }).importResources(factory(), result);

        assertThat(imported).containsExactlyElementsOf(all);
    }

    @Test
    void aStoppedRunReadsNoMorePages() {
        var server = new FakeServer(250, Integer.MAX_VALUE);

        client(server, page -> false).importResources(factory(), new SynchronizationResult());

        assertThat(server.startIndexes).containsExactly(1L);
    }

    @Test
    void aRejectedPageFailsTheImport() {
        var server = new FakeServer(10, Integer.MAX_VALUE);
        var client = client(server, page -> true);
        client.transport = (request, timeouts) -> new WireResponse(400, "{\"detail\":\"bad filter\"}");

        assertThatThrownBy(() -> client.importResources(factory(), new SynchronizationResult()))
            .isInstanceOf(InvalidResponseFromScimEndpointException.class)
            .hasMessageContaining("bad filter");
    }
}
