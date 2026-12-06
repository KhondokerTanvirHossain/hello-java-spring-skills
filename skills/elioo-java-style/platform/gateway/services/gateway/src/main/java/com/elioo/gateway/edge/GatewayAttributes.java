package com.elioo.gateway.edge;

/** Names of the exchange attributes the gateway's filters pass to one another. */
public final class GatewayAttributes {

    public static final String ROUTE_TARGET = "elioo.routeTarget";
    public static final String CLIENT_IP = "elioo.clientIp";
    public static final String USER_ID = "elioo.userId";
    public static final String AUTH_HOST = "elioo.authHost";
    public static final String CLIENT_REQUEST_ID = "elioo.clientRequestId";

    private GatewayAttributes() {
    }
}
