package com.sap.it.api.mapping

/** Local stand-in for com.sap.it.api.mapping.ValueMappingApi (test only). */
interface ValueMappingApi {
    String getMappedValue(String sourceAgency, String sourceIdentifier, String sourceValue,
                          String targetAgency, String targetIdentifier)
}
