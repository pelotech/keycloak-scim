package sh.libre.scim.jpa;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.NamedQuery;
import jakarta.persistence.NamedQueries;
import jakarta.persistence.Table;

import org.hibernate.annotations.DynamicUpdate;

@Entity
// An event's hash clear must write only BODY_HASH, so it cannot undo a
// deactivation that another transaction made at the same time.
@DynamicUpdate
@IdClass(ScimResourceId.class)
@Table(name = "SCIM_RESOURCE")
@NamedQueries({
                @NamedQuery(name = "findById", query = "from ScimResource where realmId = :realmId and componentId = :componentId and type = :type and id = :id"),
                @NamedQuery(name = "findInAllComponentsById", query = "from ScimResource where realmId = :realmId and type = :type and id = :id"),
                @NamedQuery(name = "findByExternalId", query = "from ScimResource where realmId = :realmId and componentId = :componentId and type = :type and externalId = :id"),
                @NamedQuery(name = "findByComponentAndType", query = "from ScimResource where realmId = :realmId and componentId = :componentId and type = :type"),
                @NamedQuery(name = "findMappingPage", query = "select externalId, id from ScimResource where realmId = :realmId and componentId = :componentId and type = :type order by externalId"),
                @NamedQuery(name = "findMappingPageAfter", query = "select externalId, id from ScimResource where realmId = :realmId and componentId = :componentId and type = :type and externalId > :after order by externalId"),
                @NamedQuery(name = "findExternalIdsByIds", query = "select externalId from ScimResource where realmId = :realmId and componentId = :componentId and type = :type and id in :ids"),
                @NamedQuery(name = "deleteDeactivatedByExternalId", query = "delete from ScimResource where realmId = :realmId and componentId = :componentId and type = :type and externalId = :id and deactivatedAt is not null"),
                @NamedQuery(name = "clearBodyHashInAllComponents", query = "update ScimResource set bodyHash = :hash where realmId = :realmId and type = :type and id = :id"),
                @NamedQuery(name = "clearPatchStates", query = "update ScimResource set patchState = null where realmId = :realmId and componentId = :componentId and patchState is not null"),
                @NamedQuery(name = "updatePatchState", query = "update ScimResource set patchState = :state where realmId = :realmId and componentId = :componentId and type = :type and id = :id and externalId = :externalId"),
                @NamedQuery(name = "updateVersion", query = "update ScimResource set version = :version where realmId = :realmId and componentId = :componentId and type = :type and id = :id and externalId = :externalId"),
                @NamedQuery(name = "updateBodyHashIfNull", query = "update ScimResource set bodyHash = :hash where realmId = :realmId and componentId = :componentId and type = :type and id = :id and externalId = :externalId and bodyHash is null"),
                @NamedQuery(name = "updateBodyHashIfEquals", query = "update ScimResource set bodyHash = :hash where realmId = :realmId and componentId = :componentId and type = :type and id = :id and externalId = :externalId and bodyHash = :expected")})
public class ScimResource {
        @Id
        @Column(name = "ID", nullable = false)
        private String id;

        @Id
        @Column(name = "REALM_ID", nullable = false)
        private String realmId;

        @Id
        @Column(name = "COMPONENT_ID", nullable = false)
        private String componentId;

        @Id
        @Column(name = "TYPE", nullable = false)
        private String type;

        @Id
        @Column(name = "EXTERNAL_ID", nullable = false)
        private String externalId;

        /**
         * Epoch millis when the remote resource was deactivated under
         * users-removal=deactivate; null means the mapping is live. Not part of
         * the composite PK (see the changelog comment for why).
         */
        @Column(name = "DEACTIVATED_AT")
        private Long deactivatedAt;

        /**
         * SHA-256 (hex) of the SCIM body the last refresh sent for this
         * resource. Null until a refresh sends it. Only a refresh writes it;
         * see the effective roles design.
         */
        @Column(name = "BODY_HASH", length = 64)
        private String bodyHash;

        /**
         * The server's version of the resource ({@code meta.version}, an
         * ETag), from the last create, replace or read. Null when the server
         * gave none. Only used with {@code replace-if-match}.
         */
        @Column(name = "VERSION", length = 255)
        private String version;

        /**
         * The attributes of the last user PATCH: a JSON map from each path to
         * a short hash of its value, with no values. Null when unknown; the
         * next PATCH is then full. Only used with
         * {@code users-patch-changed-only}.
         */
        @Column(name = "PATCH_STATE", length = 4000)
        private String patchState;

        public String getPatchState() {
                return patchState;
        }

        public void setPatchState(String patchState) {
                this.patchState = patchState;
        }

        public String getVersion() {
                return version;
        }

        public void setVersion(String version) {
                this.version = version;
        }

        public String getBodyHash() {
                return bodyHash;
        }

        public void setBodyHash(String bodyHash) {
                this.bodyHash = bodyHash;
        }

        public String getId() {
                return id;
        }

        public void setId(String id) {
                this.id = id;
        }

        public String getRealmId() {
                return realmId;
        }

        public void setRealmId(String realmId) {
                this.realmId = realmId;
        }

        public String getComponentId() {
                return componentId;
        }

        public void setComponentId(String componentId) {
                this.componentId = componentId;
        }

        public String getExternalId() {
                return externalId;
        }

        public void setExternalId(String externalId) {
                this.externalId = externalId;
        }

        public String getType() {
                return type;
        }

        public void setType(String type) {
                this.type = type;
        }

        public Long getDeactivatedAt() {
                return deactivatedAt;
        }

        public void setDeactivatedAt(Long deactivatedAt) {
                this.deactivatedAt = deactivatedAt;
        }

}
