package com.sap.it.api

/** Local stand-in for com.sap.it.api.ITApiFactory (test only). Tests register fakes via register(). */
class ITApiFactory {
    private static final Map<Class, Object> APIS = [:]
    static void register(Class type, Object impl) { APIS[type] = impl }
    static <T> T getApi(Class<T> type, Object context) { (T) APIS[type] }
}
