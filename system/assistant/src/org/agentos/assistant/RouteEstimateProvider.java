package org.agentos.assistant;

/** Real observations only. Implementations supply provenance and may fail; planners never invent an ETA. */
interface RouteEstimateProvider {
    record Fix(double latitude, double longitude, double accuracyMeters, long observedAt, long ageMs, boolean mock, String provider) {}
    record Estimate(String destination, String resolvedAddress, double latitude, double longitude,
                    long durationMs, double distanceMeters, long observedAt, String source, boolean trafficIncluded, Fix origin) {}
    Estimate estimate(String physicalDestination, Fix origin, long now) throws Exception;
}
