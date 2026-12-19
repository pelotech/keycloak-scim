package sh.libre.scim.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.models.KeycloakContext;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import jakarta.persistence.EntityManager;

/**
 * Pins the wire shape of the group PATCH bodies. The expected bodies are the
 * ones the SCIM SDK's PatchBuilder sent before this plugin built them itself,
 * less an empty trailing operation that the old builder chain added to each
 * member change. The end-to-end behaviours (group-patchOp fallback to PUT,
 * skip on missing mapping, PATCH actually sent) are covered by
 * {@code ScimGroupPropagationIT}.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class GroupMembershipPatchTest {

    @Mock KeycloakSession session;
    @Mock KeycloakContext context;
    @Mock RealmModel realm;
    @Mock JpaConnectionProvider jpaConnectionProvider;
    @Mock EntityManager entityManager;

    private GroupAdapter adapter;

    @BeforeEach
    void setUp() {
        when(session.getContext()).thenReturn(context);
        when(context.getRealm()).thenReturn(realm);
        when(realm.getId()).thenReturn("realm-id");
        when(session.getProvider(JpaConnectionProvider.class)).thenReturn(jpaConnectionProvider);
        when(jpaConnectionProvider.getEntityManager()).thenReturn(entityManager);

        adapter = new GroupAdapter(session, "component-id");
    }

    private static void assertSameJson(Object actual, String expected) throws Exception {
        var mapper = new ObjectMapper();
        assertThat(mapper.readTree(actual.toString())).isEqualTo(mapper.readTree(expected));
    }

    @Test
    void addBuildsSingleMemberAddOperation() throws Exception {
        // A delta add carries exactly one member value — no full-list re-send.
        assertSameJson(adapter.toMembershipPatch("user-ext-9", true), """
            {"schemas":["urn:ietf:params:scim:api:messages:2.0:PatchOp"],
             "Operations":[{"op":"add","value":[{"value":"user-ext-9"}],"path":"members"}]}""");
    }

    @Test
    void removeBuildsFilteredRemoveOperation() throws Exception {
        // RFC 7644 filter path targets exactly this member.
        assertSameJson(adapter.toMembershipPatch("user-ext-9", false), """
            {"schemas":["urn:ietf:params:scim:api:messages:2.0:PatchOp"],
             "Operations":[{"op":"remove","path":"members[value eq \\"user-ext-9\\"]"}]}""");
    }

    @Test
    void groupUpdatePatchCarriesOnlyAttributesNotMembers() throws Exception {
        adapter.setId("kc-group-1");
        adapter.setDisplayName("Engineers");

        // A group update (rename / refresh) must NOT re-send the member list:
        // membership is maintained by the delta PATCHes.
        assertSameJson(adapter.toPatch(), """
            {"schemas":["urn:ietf:params:scim:api:messages:2.0:PatchOp"],
             "Operations":[{"op":"replace","value":"Engineers","path":"displayName"},
                           {"op":"replace","value":"kc-group-1","path":"externalId"}]}""");
    }
}
