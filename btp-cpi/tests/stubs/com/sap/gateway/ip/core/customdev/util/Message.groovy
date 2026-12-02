package com.sap.gateway.ip.core.customdev.util

/**
 * Minimal local stand-in for the SAP Cloud Integration Message API.
 * Used ONLY by the local test harness; never deployed to CPI.
 */
class Message {
    private Object body
    private final Map<String, Object> headers = [:]
    private final Map<String, Object> properties = [:]

    def <T> T getBody(Class<T> type) { type == String ? (T) body?.toString() : type.cast(body) }
    Object getBody() { body }
    void setBody(Object b) { body = b }

    Map<String, Object> getHeaders() { headers }
    Object getHeader(String name, Class type) { headers[name] }
    void setHeader(String name, Object value) { headers[name] = value }

    Map<String, Object> getProperties() { properties }
    Object getProperty(String name) { properties[name] }
    void setProperty(String name, Object value) { properties[name] = value }
}
