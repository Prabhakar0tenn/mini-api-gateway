package com.prabhakar.gateway.proxy;

import java.util.List;
import java.util.Map;

/** The backend's answer, to be written back to the client. {@code attempts} = how many tries it took. */
public record ProxyResponse(int status, Map<String, List<String>> headers, byte[] body, String backendId,
                            int attempts) {
}
