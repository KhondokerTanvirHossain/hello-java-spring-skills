package com.elioo.gateway.edge;

/** Names of the exchange attributes the gateway's filters pass to one another. */
public final class GatewayAttributes {

    public static final String ROUTE_TARGET = "elioo.routeTarget";
    public static final String CLIENT_IP = "elioo.clientIp";
    public static final String USER_ID = "elioo.userId";
    public static final String AUTH_HOST = "elioo.authHost";
    public static final String CLIENT_REQUEST_ID = "elioo.clientRequestId";
    /** The route group a request belongs to (tenancy on, non-public routes). */
    public static final String ROUTE_GROUP = "elioo.routeGroup";
    /** The tenant record whose host the request came to, when it came to a tenant's host. */
    public static final String HOST_TENANT = "elioo.hostTenant";
    /** The tenant the request is bound to, once the gate has judged it. */
    public static final String TENANT = "elioo.tenant";
    /** The values of every {@code X-Subject-Ref} the caller sent, a {@code List<String>}, empty when absent. */
    public static final String SUBJECT_REFS = "elioo.subjectRefs";

    private GatewayAttributes() {
    }
}
