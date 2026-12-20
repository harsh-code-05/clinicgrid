package com.harsh.hospitalmanagement.service;

import com.harsh.hospitalmanagement.dto.LocationSuggestion;
import com.harsh.hospitalmanagement.exception.BadRequestException;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@Component
public class LgdDistrictDirectory {
    private static final String HEADER = "district_code\tdistrict_name\tstate_code\tstate_name";

    // Common clinic input abbreviations and alternative spellings, indexed by LGD state code.
    private static final Map<Integer, List<String>> STATE_ALIASES = Map.ofEntries(
            Map.entry(1, List.of("JK", "Jammu and Kashmir", "Jammu & Kashmir")),
            Map.entry(2, List.of("HP")), Map.entry(3, List.of("PB")),
            Map.entry(4, List.of("CH")), Map.entry(5, List.of("UK", "Uttarakhand", "Uttaranchal")),
            Map.entry(6, List.of("HR")), Map.entry(7, List.of("DL", "Delhi", "NCT of Delhi", "New Delhi")),
            Map.entry(8, List.of("RJ")), Map.entry(9, List.of("UP")),
            Map.entry(10, List.of("BR")), Map.entry(11, List.of("SK")), Map.entry(12, List.of("AR")),
            Map.entry(13, List.of("NL")), Map.entry(14, List.of("MN")), Map.entry(15, List.of("MZ")),
            Map.entry(16, List.of("TR")), Map.entry(17, List.of("ML")), Map.entry(18, List.of("AS")),
            Map.entry(19, List.of("WB")), Map.entry(20, List.of("JH")),
            Map.entry(21, List.of("OD", "OR", "Odisha", "Orissa")), Map.entry(22, List.of("CG")),
            Map.entry(23, List.of("MP")), Map.entry(24, List.of("GJ")),
            Map.entry(38, List.of("DH", "DN", "DD", "Dadra and Nagar Haveli and Daman and Diu",
                    "Dadra & Nagar Haveli and Daman & Diu")),
            Map.entry(27, List.of("MH")), Map.entry(28, List.of("AP")), Map.entry(29, List.of("KA")),
            Map.entry(30, List.of("GA")), Map.entry(31, List.of("LD")), Map.entry(32, List.of("KL")),
            Map.entry(33, List.of("TN")), Map.entry(34, List.of("PY", "Puducherry", "Pondicherry")),
            Map.entry(35, List.of("AN", "Andaman and Nicobar Islands", "Andaman & Nicobar Islands")),
            Map.entry(36, List.of("TG", "TS")), Map.entry(37, List.of("LA")));

    private final Map<String, LocationSuggestion> districts;
    private final Map<String, DirectoryLocation> localLocationsById;
    private final List<DirectoryLocation> localLocations;
    private final Map<String, String> canonicalStates;
    private final Map<String, Set<String>> stateValues;
    private final List<StateOption> practiceStates;
    private final Map<Integer, Integer> districtStateCodes;

    private static final Map<String, Set<String>> LOCATION_ALIASES = Map.ofEntries(
            Map.entry("bandra kurla complex", Set.of("bkc", "bandra kurla complex")),
            Map.entry("delhi", Set.of("delhi", "new delhi")),
            Map.entry("gurugram", Set.of("gurgaon", "gurugram")),
            Map.entry("bengaluru", Set.of("bangalore", "bengaluru")),
            Map.entry("mumbai", Set.of("bombay", "mumbai")),
            Map.entry("kolkata", Set.of("calcutta", "kolkata")),
            Map.entry("chennai", Set.of("madras", "chennai")),
            Map.entry("kanpur", Set.of("kanpur", "kanpur nagar", "कानपुर", "कानपुर नगर")),
            Map.entry("prayagraj", Set.of("allahabad", "prayagraj")),
            Map.entry("varanasi", Set.of("banaras", "kashi", "varanasi")),
            Map.entry("visakhapatnam", Set.of("vizag", "visakhapatnam")),
            Map.entry("thiruvananthapuram", Set.of("trivandrum", "thiruvananthapuram")),
            Map.entry("kozhikode", Set.of("calicut", "kozhikode")),
            Map.entry("puducherry", Set.of("pondicherry", "puducherry")),
            Map.entry("mysuru", Set.of("mysore", "mysuru")),
            Map.entry("mangaluru", Set.of("mangalore", "mangaluru")),
            Map.entry("vadodara", Set.of("baroda", "vadodara"))
    );

    public static Set<String> locationAliases(String name) {
        if (name == null || name.isBlank()) {
            return Set.of();
        }
        String norm = normalize(name);
        for (var entry : LOCATION_ALIASES.entrySet()) {
            if (entry.getKey().equals(norm) || entry.getValue().contains(norm)) {
                return entry.getValue();
            }
        }
        return Set.of(norm);
    }

    public static String canonicalLocationName(String name) {
        if (name == null || name.isBlank()) {
            return "";
        }
        String norm = normalize(name);
        for (var entry : LOCATION_ALIASES.entrySet()) {
            if (entry.getKey().equals(norm) || entry.getValue().contains(norm)) {
                return entry.getKey();
            }
        }
        return norm;
    }

    public record DirectoryLocation(
            String id,
            String name,
            LocationSuggestion.Type type,
            String state,
            String parentCity,
            double latitude,
            double longitude
    ) {
        public LocationSuggestion toSuggestion() {
            return new LocationSuggestion(id, name, state, parentCity, type, LocationSuggestion.Source.LOCAL_DIRECTORY, id);
        }
    }

    public record StateOption(int code, String name, List<DistrictOption> districts) {}

    public record DistrictOption(int code, String name) {}

    public record DistrictDetails(int stateCode, String stateName, int districtCode, String districtName) {}

    public LgdDistrictDirectory() {
        this("locations/lgd-districts.tsv", "locations/india-localities.tsv");
    }

    LgdDistrictDirectory(String districtResource, String localitiesResource) {
        Map<String, LocationSuggestion> rows = new LinkedHashMap<>();
        Map<Integer, String> states = new HashMap<>();
        Map<Integer, List<DistrictOption>> districtsByState = new HashMap<>();
        Map<Integer, Integer> stateByDistrict = new HashMap<>();
        try (var reader = new BufferedReader(new InputStreamReader(
                new ClassPathResource(districtResource).getInputStream(), StandardCharsets.UTF_8))) {
            if (!HEADER.equals(reader.readLine())) {
                throw new IllegalStateException("Unexpected LGD district directory header");
            }
            String line;
            while ((line = reader.readLine()) != null) {
                String[] fields = line.split("\t", -1);
                if (fields.length != 4 || !fields[0].matches("[1-9][0-9]{0,8}") || fields[1].isBlank()
                        || !fields[2].matches("[1-9][0-9]?") || fields[3].isBlank()) {
                    throw new IllegalStateException("Invalid LGD district directory row");
                }
                int stateCode = Integer.parseInt(fields[2]);
                String oldState = states.putIfAbsent(stateCode, fields[3]);
                if (oldState != null && !oldState.equals(fields[3])) {
                    throw new IllegalStateException("Inconsistent LGD state name");
                }
                var district = new LocationSuggestion(fields[0], fields[1], fields[3], null,
                        LocationSuggestion.Type.DISTRICT, LocationSuggestion.Source.LGD, null);
                if (rows.putIfAbsent(district.id(), district) != null) {
                    throw new IllegalStateException("Duplicate LGD district code");
                }
                int districtCode = Integer.parseInt(district.id());
                districtsByState.computeIfAbsent(stateCode, ignored -> new ArrayList<>())
                        .add(new DistrictOption(districtCode, district.name()));
                stateByDistrict.put(districtCode, stateCode);
            }
        } catch (IOException e) {
            throw new IllegalStateException("Cannot load the bundled LGD district directory", e);
        }
        if (!states.keySet().equals(STATE_ALIASES.keySet())) {
            throw new IllegalStateException("LGD district directory must cover all Indian states and Union Territories");
        }
        districts = Map.copyOf(rows);
        districtStateCodes = Map.copyOf(stateByDistrict);
        practiceStates = states.entrySet().stream()
                .map(entry -> new StateOption(entry.getKey(), entry.getValue(),
                        districtsByState.get(entry.getKey()).stream()
                                .sorted(Comparator.comparing(DistrictOption::name, String.CASE_INSENSITIVE_ORDER)
                                        .thenComparingInt(DistrictOption::code))
                                .toList()))
                .sorted(Comparator.comparing(StateOption::name, String.CASE_INSENSITIVE_ORDER))
                .toList();
        Map<String, String> names = new HashMap<>();
        Map<String, Set<String>> variants = new HashMap<>();
        states.forEach((code, name) -> {
            Set<String> values = Stream.concat(Stream.of(name), STATE_ALIASES.get(code).stream())
                    .map(LgdDistrictDirectory::normalize).collect(Collectors.toUnmodifiableSet());
            values.forEach(value -> names.put(value, name));
            variants.put(name, values);
        });
        canonicalStates = Map.copyOf(names);
        stateValues = Map.copyOf(variants);

        Map<String, DirectoryLocation> localRows = new LinkedHashMap<>();
        List<DirectoryLocation> localList = new ArrayList<>();
        int cityCount = 0;
        try (var reader = new BufferedReader(new InputStreamReader(
                new ClassPathResource(localitiesResource).getInputStream(), StandardCharsets.UTF_8))) {
            String header = reader.readLine();
            if (!"id\tname\ttype\tstate\tparent_city\tlatitude\tlongitude".equals(header)) {
                throw new IllegalStateException("Unexpected Indian localities directory header");
            }
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) continue;
                String[] fields = line.split("\t", -1);
                if (fields.length != 7 || fields[0].isBlank() || fields[1].isBlank() || fields[2].isBlank()
                        || fields[3].isBlank() || fields[5].isBlank() || fields[6].isBlank()) {
                    throw new IllegalStateException("Invalid Indian localities directory row: " + line);
                }
                String id = fields[0].strip();
                String name = fields[1].strip();
                LocationSuggestion.Type type = LocationSuggestion.Type.valueOf(fields[2].strip());
                String rawState = fields[3].strip();
                String state = canonicalStates.get(normalize(rawState));
                if (state == null) {
                    throw new IllegalStateException("Unknown state in localities directory: " + rawState);
                }
                String parentCity = fields[4].isBlank() ? null : fields[4].strip();
                if (type == LocationSuggestion.Type.AREA && (parentCity == null || parentCity.isBlank())) {
                    throw new IllegalStateException("Localities directory contains AREA without parentCity: " + line);
                }
                if (type == LocationSuggestion.Type.CITY) {
                    cityCount++;
                }
                double latitude = Double.parseDouble(fields[5].strip());
                double longitude = Double.parseDouble(fields[6].strip());
                if (!Double.isFinite(latitude) || !Double.isFinite(longitude)
                        || latitude < -90.0 || latitude > 90.0 || longitude < -180.0 || longitude > 180.0) {
                    throw new IllegalStateException("Invalid coordinates in localities directory: " + line);
                }
                var loc = new DirectoryLocation(id, name, type, state, parentCity, latitude, longitude);
                if (localRows.putIfAbsent(id, loc) != null) {
                    throw new IllegalStateException("Duplicate ID in localities directory: " + id);
                }
                localList.add(loc);
            }
            if (cityCount == 0) {
                throw new IllegalStateException("Localities directory contains no valid CITY entries: " + localitiesResource);
            }
        } catch (IOException e) {
            throw new IllegalStateException("Cannot load bundled Indian localities directory: " + localitiesResource, e);
        }
        localLocationsById = Map.copyOf(localRows);
        localLocations = List.copyOf(localList);
    }

    public Optional<LocationSuggestion> find(String districtCode) {
        if (districtCode == null) {
            return Optional.empty();
        }
        var district = districts.get(districtCode);
        if (district != null) {
            return Optional.of(district);
        }
        var local = localLocationsById.get(districtCode);
        return local == null ? Optional.empty() : Optional.of(local.toSuggestion());
    }

    List<LocationSuggestion> searchDistricts(String input, int limit) {
        String query = normalize(input);
        return districts.values().stream()
                .filter(district -> normalize(district.name()).contains(query) || normalize(district.state()).contains(query))
                .sorted(Comparator.comparingInt((LocationSuggestion district) -> rankCandidate(district.name(), query))
                        .thenComparing(LocationSuggestion::name, String.CASE_INSENSITIVE_ORDER)
                        .thenComparing(LocationSuggestion::state)
                        .thenComparing(LocationSuggestion::id))
                .limit(limit).toList();
    }

    List<LocationSuggestion> search(String input, int limit) {
        String query = normalize(input);
        List<LocationSuggestion> results = new ArrayList<>();
        Set<String> seen = new HashSet<>();

        record ScoredItem(LocationSuggestion item, int score, int typePriority, String name, String state, String id) {}
        List<ScoredItem> candidates = new ArrayList<>();

        for (DirectoryLocation loc : localLocations) {
            int score = rankCandidate(loc.name(), query);
            if (score > 2) {
                if (loc.parentCity() != null && normalize(loc.parentCity()).contains(query)) {
                    score = 4;
                } else if (normalize(loc.state()).contains(query)) {
                    score = 5;
                } else {
                    continue;
                }
            }
            int typePriority = loc.type() == LocationSuggestion.Type.CITY ? 0 : 2;
            candidates.add(new ScoredItem(loc.toSuggestion(), score, typePriority, loc.name(), loc.state(), loc.id()));
        }

        for (LocationSuggestion district : districts.values()) {
            int score = rankCandidate(district.name(), query);
            if (score > 2) {
                if (normalize(district.state()).contains(query)) {
                    score = 5;
                } else {
                    continue;
                }
            }
            int typePriority = 1; // DISTRICT
            candidates.add(new ScoredItem(district, score, typePriority, district.name(), district.state(), district.id()));
        }

        candidates.sort(Comparator.comparingInt(ScoredItem::score)
                .thenComparingInt(ScoredItem::typePriority)
                .thenComparing(ScoredItem::name, String.CASE_INSENSITIVE_ORDER)
                .thenComparing(ScoredItem::state)
                .thenComparing(ScoredItem::id));

        for (ScoredItem candidate : candidates) {
            String key = candidate.item().type() + ":" + normalize(candidate.item().name()) + ":"
                    + normalize(candidate.item().state()) + ":"
                    + (candidate.item().parentCity() == null ? "" : normalize(candidate.item().parentCity()));
            if (seen.add(key)) {
                results.add(candidate.item());
                if (results.size() >= limit) {
                    break;
                }
            }
        }

        return results;
    }

    public Optional<LocationSuggestion> nearestCity(double latitude, double longitude) {
        if (!isWithinIndianTerritory(latitude, longitude)) {
            return Optional.empty();
        }
        final double maxRadiusKm = 50.0;
        DirectoryLocation closest = null;
        double minDistance = Double.MAX_VALUE;

        for (DirectoryLocation loc : localLocations) {
            if (loc.type() != LocationSuggestion.Type.CITY) continue;
            double dist = haversineDistanceKm(latitude, longitude, loc.latitude(), loc.longitude());
            if (dist < minDistance) {
                minDistance = dist;
                closest = loc;
            }
        }

        if (closest != null && minDistance <= maxRadiusKm) {
            return Optional.of(closest.toSuggestion());
        }
        return Optional.empty();
    }

    private static boolean isWithinIndianTerritory(double lat, double lon) {
        if (lat < 6.7 || lat > 37.2 || lon < 68.1 || lon > 97.4) {
            return false;
        }
        // Maritime & international waters south of mainland India (lat < 8.0°N and west of Andaman lon < 92.0°E)
        if (lat < 8.0 && lon < 92.0) {
            return false;
        }
        // Sri Lanka territorial exclusion
        if (lat >= 5.8 && lat <= 10.0 && lon >= 79.5 && lon <= 82.0) {
            return false;
        }
        // 1. Pakistan borders:
        // - Punjab / Lahore region west of international border (Attari/Wagah ~74.57°E)
        if (lat >= 30.5 && lat <= 32.5 && lon < 74.55) {
            return false;
        }
        // - Northern Pakistan / Sialkot / Rawalpindi / Islamabad west of ~73.9°E
        if (lat >= 32.5 && lat <= 34.5 && lon < 73.90) {
            return false;
        }
        // - Rajasthan / Sindh border region west of ~69.5°E
        if (lat >= 24.5 && lat <= 28.5 && lon < 69.50) {
            return false;
        }
        // 2. Nepal borders:
        // - Central & Northern Nepal
        if (lat >= 27.4 && lat <= 30.4 && lon >= 80.1 && lon <= 88.19) {
            return false;
        }
        // - Eastern Nepal corridor west of Mechi river (~88.19°E) near Siliguri (covers Jhapa/Morang/Kakarbhitta)
        if (lat >= 26.35 && lat < 27.4 && lon >= 87.0 && lon <= 88.19) {
            return false;
        }
        // 3. Bhutan border (core territory avoiding Tawang at lon > 91.8°E and Sikkim at lon < 88.9°E)
        if (lat >= 27.1 && lat <= 28.2 && lon >= 89.0 && lon <= 91.50) {
            return false;
        }
        // 4. Bangladesh borders:
        // - Central corridor (including Akhaura near Agartala)
        if (lat >= 21.5 && lat <= 25.5 && lon > 88.9 && lon < 91.27) {
            return false;
        }
        // - Satchari / Habiganj / Chunarughat border corridor west of Tripura border (~91.60°E)
        if (lat >= 24.0 && lat <= 24.5 && lon > 88.9 && lon < 91.60) {
            return false;
        }
        // - Southeastern coastal corridor (Chittagong)
        if (lat >= 21.5 && lat <= 23.0 && lon >= 91.27 && lon < 92.2) {
            return false;
        }
        // - Northern Bangladesh corridor (Tetulia / Panchagarh / Banglabandha) south of Siliguri
        if (lat >= 25.5 && lat <= 26.65 && lon >= 88.25 && lon <= 88.65) {
            return false;
        }
        // 5. Myanmar borders (east of Mizoram / Chin State border ~93.5°E)
        if (lat >= 21.5 && lat <= 24.0 && lon > 93.50) {
            return false;
        }
        return true;
    }

    private static double haversineDistanceKm(double lat1, double lon1, double lat2, double lon2) {
        final double r = 6371.0;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        double c = 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
        return r * c;
    }

    public Optional<String> canonicalState(String value) {
        if (value == null || value.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(canonicalStates.get(normalize(value)));
    }

    public Set<String> stateValues(String state) {
        return canonicalState(state).map(stateValues::get).orElse(Set.of());
    }

    public List<StateOption> practiceStates() {
        return practiceStates;
    }

    public Optional<DistrictDetails> findDistrict(Integer districtCode) {
        if (districtCode == null || districtCode <= 0) {
            return Optional.empty();
        }
        Integer stateCode = districtStateCodes.get(districtCode);
        LocationSuggestion suggestion = districts.get(districtCode.toString());
        if (stateCode == null || suggestion == null) {
            return Optional.empty();
        }
        return Optional.of(new DistrictDetails(stateCode, suggestion.state(), districtCode, suggestion.name()));
    }

    public int requirePracticeDistrict(Integer stateCode, Integer districtCode) {
        if (stateCode == null || districtCode == null) {
            throw new BadRequestException("Practice state and district are required");
        }
        Integer districtState = districtStateCodes.get(districtCode);
        if (districtState == null) {
            throw new BadRequestException("Select a valid practice district");
        }
        if (!districtState.equals(stateCode)) {
            throw new BadRequestException("Practice district does not belong to the selected state");
        }
        return districtCode;
    }

    static String normalize(String value) {
        return value.strip().toLowerCase(Locale.ROOT);
    }

    private static int rankCandidate(String name, String query) {
        String normalized = normalize(name);
        if (normalized.equals(query)) {
            return 0;
        }
        if (normalized.startsWith(query)) {
            return 1;
        }
        Set<String> aliases = locationAliases(name);
        for (String alias : aliases) {
            if (alias.equals(query)) return 0;
            if (alias.startsWith(query)) return 1;
        }
        if (normalized.contains(query)) {
            return 2;
        }
        for (String alias : aliases) {
            if (alias.contains(query)) return 2;
        }
        return 3;
    }
}
