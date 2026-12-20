package com.harsh.hospitalmanagement.service;

import com.harsh.hospitalmanagement.dto.LocationSuggestion;
import com.harsh.hospitalmanagement.exception.BadRequestException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.net.SocketTimeoutException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static com.harsh.hospitalmanagement.dto.LocationSuggestion.Source.GOOGLE_GEOCODING;
import static com.harsh.hospitalmanagement.dto.LocationSuggestion.Source.GOOGLE_PLACES;
import static com.harsh.hospitalmanagement.dto.LocationSuggestion.Type.AREA;
import static com.harsh.hospitalmanagement.dto.LocationSuggestion.Type.CITY;
import static com.harsh.hospitalmanagement.dto.LocationSuggestion.Type.DISTRICT;
import static com.harsh.hospitalmanagement.service.LocationSearchService.GoogleStatus.AVAILABLE;
import static com.harsh.hospitalmanagement.service.LocationSearchService.GoogleStatus.DISABLED;
import static com.harsh.hospitalmanagement.service.LocationSearchService.GoogleStatus.UNAVAILABLE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

class LocationSearchServiceTest {
    private static final String AUTOCOMPLETE = "https://places.googleapis.com/v1/places:autocomplete";
    private static final String TOKEN = "7a0b3948-1abc-4a11-812e-5537b3ad0861";
    private static final String EMPTY = "{\"suggestions\":[]}";
    private static final String MUMBAI_AREA = """
            {"suggestions":[{"placePrediction":{
              "placeId":"central_id","types":["sublocality_level_1","sublocality","political"],
              "structuredFormat":{"mainText":{"text":"Mumbai Central"},
                                  "secondaryText":{"text":"Mumbai, Maharashtra, India"}}
            }}]}
            """;
    private static final String IN_ADDRESS = """
            {"longText":"Maharashtra","shortText":"MH","types":["administrative_area_level_1"]},
            {"longText":"India","shortText":"IN","types":["country"]},
            {"longText":"Mumbai","types":["locality"]}
            """;
    private RestClient client;
    private MockRestServiceServer server;
    private LocationSearchService locations;

    @BeforeEach
    void setUp() {
        var builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).ignoreExpectOrder(true).build();
        client = builder.build();
        locations = new LocationSearchService(new LgdDistrictDirectory(), new GooglePlacesAutocomplete("synthetic-key", client));
    }

    @ParameterizedTest
    @CsvSource({"mum,Mumbai,Maharashtra,maharashtra", "kan,Kanpur,Uttar Pradesh,Uttar Pradesh",
                "luc,Lucknow,Uttar Pradesh,Uttar Pradesh", "del,Delhi,Delhi,India"})
    void returnsCityFromIndiaOnlySessionRequestsWithNoDatabase(String input, String city, String state, String secondary) {
        expectAutocomplete(input, "(cities)").andRespond(withSuccess("""
                {"suggestions":[{"placePrediction":{"placeId":"city_id","types":["locality"],
                   "structuredFormat":{"mainText":{"text":"%s"},"secondaryText":{"text":"%s"}}}}]}
                """.formatted(city, secondary), MediaType.APPLICATION_JSON));
        expectAutocomplete(input, "(regions)").andRespond(withSuccess(EMPTY, MediaType.APPLICATION_JSON));

        var result = locations.search(input, TOKEN);

        assertThat(result.googleStatus()).isEqualTo(AVAILABLE);
        assertThat(result.suggestions()).contains(new LocationSuggestion("city_id", city, state, null,
                CITY, GOOGLE_PLACES, "city_id"));
        server.verify();
    }

    @Test
    void keepsDistrictAndCityDistinctWhileDeduplicatingCityAndAreaPredictions() {
        expectAutocomplete("mum", "(cities)").andRespond(withSuccess("""
                {"suggestions":[
                  {"placePrediction":{"placeId":"mumbai_id","types":["locality"],
                    "structuredFormat":{"mainText":{"text":"Mumbai"},"secondaryText":{"text":"Maharashtra, India"}}}},
                  {"placePrediction":{"placeId":"dubai_id","types":["locality"],
                    "structuredFormat":{"mainText":{"text":"Dubai"},"secondaryText":{"text":"United Arab Emirates"}}}}
                ]}
                """, MediaType.APPLICATION_JSON));
        expectAutocomplete("mum", "(regions)").andRespond(withSuccess("""
                {"suggestions":[
                  {"placePrediction":{"placeId":"mumbai_id","types":["locality"],
                    "structuredFormat":{"mainText":{"text":"Mumbai"},"secondaryText":{"text":"Maharashtra, India"}}}},
                  {"placePrediction":{"placeId":"duplicate_name","types":["locality"],
                    "structuredFormat":{"mainText":{"text":" MUMBAI "},"secondaryText":{"text":"Maharashtra, India"}}}},
                  {"placePrediction":{"placeId":"central_id","types":["sublocality"],
                    "structuredFormat":{"mainText":{"text":"Mumbai Central"},
                                        "secondaryText":{"text":"Mumbai, Maharashtra, India"}}}},
                  {"placePrediction":{"placeId":"postal_id","types":["postal_code"],
                    "structuredFormat":{"mainText":{"text":"400001"},
                                        "secondaryText":{"text":"Mumbai, Maharashtra, India"}}}}
                ]}
                """, MediaType.APPLICATION_JSON));

        var results = locations.search("mum", TOKEN).suggestions();

        assertThat(results.stream().filter(location -> location.type() == CITY).map(LocationSuggestion::name))
                .containsExactly("Mumbai");
        assertThat(results).contains(new LocationSuggestion("central_id", "Mumbai Central", "Maharashtra",
                "Mumbai", AREA, GOOGLE_PLACES, "central_id"));
        assertThat(results).anyMatch(location -> location.type() == DISTRICT && location.name().equals("Mumbai"));
        assertThat(results).noneMatch(location -> location.name().equals("Dubai") || location.name().equals("400001"));
        server.verify();
    }

    @Test
    void searchesOfficialDistrictsWithoutGoogleOrClinicData() {
        var offline = new LocationSearchService(new LgdDistrictDirectory(), new GooglePlacesAutocomplete("", client));

        var result = offline.search("PUR NaG", TOKEN);

        assertThat(result.googleStatus()).isEqualTo(DISABLED);
        assertThat(result.suggestions()).anyMatch(location -> location.id().equals("157")
                && location.type() == DISTRICT && location.state().equals("Uttar Pradesh"));
        assertThat(offline.search("zzzzzzz", TOKEN).suggestions()).isEmpty();
        assertThat(offline.search("an", TOKEN).suggestions()).hasSize(12);
        server.verify();
    }

    @Test
    void retainsDistrictsWhenGoogleTimesOutOrReturnsQuotaError() {
        expectAutocomplete("luc", "(cities)").andRespond(withException(new SocketTimeoutException()));
        expectAutocomplete("luc", "(regions)").andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS));

        var result = locations.search("luc", TOKEN);

        assertThat(result.googleStatus()).isEqualTo(UNAVAILABLE);
        assertThat(result.suggestions()).extracting(LocationSuggestion::name).contains("Lucknow");
        assertThat(result.suggestions()).anyMatch(location -> location.type() == DISTRICT);
        assertThat(result.suggestions()).anyMatch(location -> location.type() == CITY);
        server.verify();
    }

    @Test
    void onlyResolvesIssuedSelectionOnceAndConfirmsTheParentCity() {
        expectAutocomplete("mum", "(cities)").andRespond(withSuccess(EMPTY, MediaType.APPLICATION_JSON));
        expectAutocomplete("mum", "(regions)").andRespond(withSuccess(MUMBAI_AREA, MediaType.APPLICATION_JSON));
        server.expect(requestTo("https://places.googleapis.com/v1/places/central_id?languageCode=en&sessionToken=" + TOKEN))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("X-Goog-FieldMask", "id,types,addressComponents.longText,addressComponents.shortText,addressComponents.types"))
                .andRespond(withSuccess("""
                        {"id":"central_id","types":["sublocality_level_1","sublocality"],"addressComponents":[
                          {"longText":"Mumbai Central","types":["sublocality_level_1","sublocality"]},%s
                        ]}
                        """.formatted(IN_ADDRESS), MediaType.APPLICATION_JSON));

        locations.search("mum", TOKEN);

        assertThatThrownBy(() -> locations.resolvePrediction("unissued_id", TOKEN))
                .isInstanceOf(BadRequestException.class);
        assertThat(locations.resolvePrediction("central_id", TOKEN))
                .contains(new LocationSuggestion("central_id", "Mumbai Central", "Maharashtra", "Mumbai",
                        AREA, GOOGLE_PLACES, "central_id"));
        assertThatThrownBy(() -> locations.resolvePrediction("central_id", TOKEN))
                .isInstanceOf(BadRequestException.class);
        assertThat(locations.search("mum", TOKEN).googleStatus()).isEqualTo(UNAVAILABLE);
        server.verify();
    }

    @Test
    void reverseGeocodesRoundedCoordinatesAndAcceptsOnlyIndianLocalities() {
        server.expect(requestTo("https://geocode.googleapis.com/v4/geocode/location/19.076,72.878?languageCode=en&types=locality"))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("X-Goog-Api-Key", "synthetic-key"))
                .andRespond(withSuccess("""
                        {"results":[{"placeId":"dubai_id","types":["locality"],"addressComponents":[
                          {"longText":"United Arab Emirates","shortText":"AE","types":["country"]}]},
                          {"placeId":"mumbai_id","types":["locality"],"addressComponents":[%s]}]}
                        """.formatted(IN_ADDRESS), MediaType.APPLICATION_JSON));

        assertThat(locations.nearby(new BigDecimal("19.07605"), new BigDecimal("72.87771")))
                .contains(new LocationSuggestion("mumbai_id", "Mumbai", "Maharashtra", null,
                        CITY, GOOGLE_GEOCODING, "mumbai_id"));
        server.verify();
    }

    @Test
    void validatesSearchAndTypedLocationBeforeProviderUse() {
        assertThatThrownBy(() -> locations.search("m", TOKEN)).isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> locations.search("m".repeat(101), TOKEN)).isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> locations.search("mum", "bad")).isInstanceOf(BadRequestException.class);
        assertThatThrownBy(() -> locations.resolveFilter("central_id", "AREA", "Mumbai Central", "Maharashtra", null))
                .isInstanceOf(BadRequestException.class);
        assertThat(locations.resolveFilter("central_id", "AREA", "Mumbai Central", "Maharashtra", "Mumbai").locality())
                .isEqualTo("mumbai central");
        assertThat(locations.resolveFilter("157", "DISTRICT", null, null, null).districtCode()).isEqualTo(157);
        server.verify();
    }

    @Test
    void failedSessionsDoNotExhaustCapacityForLaterSuggestions() {
        var provider = mock(GooglePlacesAutocomplete.class);
        when(provider.enabled()).thenReturn(true);
        var search = new LocationSearchService(new LgdDistrictDirectory(), provider);
        for (int i = 0; i < 512; i++) {
            search.search("xx", UUID.randomUUID().toString());
        }
        var format = new GooglePlacesAutocomplete.StructuredFormat(
                new GooglePlacesAutocomplete.Text("Mumbai"), new GooglePlacesAutocomplete.Text("Maharashtra, India"));
        when(provider.search(eq("mum"), eq("(cities)"), anyString())).thenReturn(Optional.of(List.of(
                new GooglePlacesAutocomplete.Prediction("city_id", List.of("locality"), format))));

        assertThat(search.search("mum", TOKEN).suggestions())
                .anyMatch(location -> location.type() == CITY && location.id().equals("city_id"));
    }

    @Test
    void offlineSearchFindsRecognizableLocalityBandraWhenGoogleIsDisabled() {
        var offline = new LocationSearchService(new LgdDistrictDirectory(), new GooglePlacesAutocomplete("", client));

        var result = offline.search("bandra", TOKEN);

        assertThat(result.googleStatus()).isEqualTo(DISABLED);
        assertThat(result.suggestions()).isNotEmpty();
        assertThat(result.suggestions()).extracting(LocationSuggestion::name)
                .contains("Bandra", "Bandra West", "Bandra East");
        assertThat(result.suggestions()).allMatch(s -> "Maharashtra".equals(s.state()));
        assertThat(result.suggestions().stream().filter(s -> s.type() == AREA))
                .allMatch(s -> "Mumbai".equals(s.parentCity()) && s.source() == LocationSuggestion.Source.LOCAL_DIRECTORY);
    }

    @Test
    void offlineSearchHandlesCaseInsensitivityAndWhitespace() {
        var offline = new LocationSearchService(new LgdDistrictDirectory(), new GooglePlacesAutocomplete("", client));

        var resultUpper = offline.search("  BANDRA  ", TOKEN);
        var resultMixed = offline.search("BaNdRa", TOKEN);

        assertThat(resultUpper.suggestions()).extracting(LocationSuggestion::name)
                .contains("Bandra", "Bandra West", "Bandra East");
        assertThat(resultMixed.suggestions()).extracting(LocationSuggestion::name)
                .contains("Bandra", "Bandra West", "Bandra East");
    }

    @Test
    void offlineNearbyResolvesCoordinatesNearMumbaiWhenGoogleIsDisabled() {
        var offline = new LocationSearchService(new LgdDistrictDirectory(), new GooglePlacesAutocomplete("", client));

        // Coordinates for Bandra, Mumbai
        var nearby = offline.nearby(new BigDecimal("19.0596"), new BigDecimal("72.8295"));

        assertThat(nearby).isPresent();
        assertThat(nearby.get().name()).isEqualTo("Mumbai");
        assertThat(nearby.get().state()).isEqualTo("Maharashtra");
        assertThat(nearby.get().type()).isEqualTo(CITY);
        assertThat(nearby.get().source()).isEqualTo(LocationSuggestion.Source.LOCAL_DIRECTORY);
    }

    @Test
    void nearbyBkcUsesBundledCityWhenConfiguredGeocodingIsUnavailable() {
        server.expect(requestTo(org.hamcrest.Matchers.startsWith(
                        "https://geocode.googleapis.com/v4/geocode/location/19.064,72.866")))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));

        var nearby = locations.nearby(new BigDecimal("19.064"), new BigDecimal("72.866"));

        assertThat(nearby).hasValueSatisfying(location -> {
            assertThat(location.name()).isEqualTo("Mumbai");
            assertThat(location.state()).isEqualTo("Maharashtra");
            assertThat(location.type()).isEqualTo(CITY);
            assertThat(location.source()).isEqualTo(LocationSuggestion.Source.LOCAL_DIRECTORY);
        });
        server.verify();
    }

    @Test
    void offlineNearbyReturnsEmptyWhenCoordinatesAreOutsideIndia() {
        var offline = new LocationSearchService(new LgdDistrictDirectory(), new GooglePlacesAutocomplete("", client));

        // London coordinates
        var london = offline.nearby(new BigDecimal("51.5074"), new BigDecimal("-0.1278"));
        assertThat(london).isEmpty();

        // High sea coordinates in Indian ocean (> 1000 km away)
        var ocean = offline.nearby(new BigDecimal("0.0"), new BigDecimal("80.0"));
        assertThat(ocean).isEmpty();
    }

    @Test
    void resolveFilterSupportsLocalDirectoryAreaAndCity() {
        var filterArea = locations.resolveFilter("loc-mumbai-bandra", "AREA", "Bandra", "Maharashtra", "Mumbai");
        assertThat(filterArea.city()).isEqualTo("mumbai");
        assertThat(filterArea.states()).contains("maharashtra", "mh");
        assertThat(filterArea.locality()).isEqualTo("bandra");
        assertThat(filterArea.districtCode()).isNull();

        var filterCity = locations.resolveFilter("loc-city-mumbai", "CITY", "Mumbai", "Maharashtra", null);
        assertThat(filterCity.city()).isEqualTo("mumbai");
        assertThat(filterCity.states()).contains("maharashtra", "mh");
        assertThat(filterCity.locality()).isNull();
        assertThat(filterCity.districtCode()).isNull();
    }

    @Test
    void literalBkcQueryResolvesBandraKurlaComplexOffline() {
        var offline = new LocationSearchService(new LgdDistrictDirectory(), new GooglePlacesAutocomplete("", client));
        var result = offline.search("bkc", null);

        assertThat(result.googleStatus()).isEqualTo(DISABLED);
        assertThat(result.suggestions()).extracting(LocationSuggestion::name).contains("Bandra Kurla Complex");
        assertThat(result.suggestions()).extracting(LocationSuggestion::parentCity).contains("Mumbai");
    }

    @Test
    void searchReturnsBundledLocalitiesWhenGoogleAvailableYieldsZeroPredictions() {
        server.expect(requestTo(AUTOCOMPLETE)).andRespond(withSuccess(EMPTY, MediaType.APPLICATION_JSON));
        server.expect(requestTo(AUTOCOMPLETE)).andRespond(withSuccess(EMPTY, MediaType.APPLICATION_JSON));

        var result = locations.search("bkc", TOKEN);

        assertThat(result.googleStatus()).isEqualTo(AVAILABLE);
        assertThat(result.suggestions()).extracting(LocationSuggestion::name).contains("Bandra Kurla Complex");
        assertThat(result.suggestions()).extracting(LocationSuggestion::parentCity).contains("Mumbai");
    }

    @Test
    void offlineSearchForMumbaiRanksBothCityAndDistrictAtTop() {
        var offline = new LocationSearchService(new LgdDistrictDirectory(), new GooglePlacesAutocomplete("", client));
        var result = offline.search("mumbai", null);

        assertThat(result.suggestions()).isNotEmpty();
        var topThree = result.suggestions().stream().limit(3).toList();
        assertThat(topThree).extracting(LocationSuggestion::type)
                .contains(CITY, DISTRICT);
        assertThat(topThree).extracting(LocationSuggestion::name)
                .contains("Mumbai");
    }

    @Test
    void offlineNearbyRejectsCoordinatesNearBorderOutsideIndia() {
        var offline = new LocationSearchService(new LgdDistrictDirectory(), new GooglePlacesAutocomplete("", client));

        // Pakistan coordinates:
        // Lahore (~51 km from Amritsar, west of Wagah/Attari)
        assertThat(offline.nearby(new BigDecimal("31.5204"), new BigDecimal("74.3587"))).isEmpty();
        // Sialkot (~40 km from Jammu, west of border)
        assertThat(offline.nearby(new BigDecimal("32.4945"), new BigDecimal("74.5229"))).isEmpty();
        // Islamabad
        assertThat(offline.nearby(new BigDecimal("33.6844"), new BigDecimal("73.0479"))).isEmpty();
        // Hyderabad, Sindh
        assertThat(offline.nearby(new BigDecimal("25.3960"), new BigDecimal("68.3578"))).isEmpty();

        // Nepal coordinates:
        // Kathmandu
        assertThat(offline.nearby(new BigDecimal("27.7172"), new BigDecimal("85.3240"))).isEmpty();
        // Kakarbhitta, Nepal (~26 km from Siliguri, west of Mechi river)
        assertThat(offline.nearby(new BigDecimal("26.6500"), new BigDecimal("88.1100"))).isEmpty();
        // Kakarbhitta precise border station (26.64488°N, 88.16194°E)
        assertThat(offline.nearby(new BigDecimal("26.64488"), new BigDecimal("88.16194"))).isEmpty();

        // Bhutan coordinates:
        // Thimphu
        assertThat(offline.nearby(new BigDecimal("27.4728"), new BigDecimal("89.6393"))).isEmpty();

        // Bangladesh coordinates:
        // Akhaura (~8.7 km from Agartala, across international border)
        assertThat(offline.nearby(new BigDecimal("23.8700"), new BigDecimal("91.2100"))).isEmpty();
        // Satchari National Park, Habiganj (~37 km from Agartala)
        assertThat(offline.nearby(new BigDecimal("24.1250"), new BigDecimal("91.4580"))).isEmpty();
        // Chunarughat, Habiganj (24.197456°N, 91.517137°E, ~47 km from Agartala across border)
        assertThat(offline.nearby(new BigDecimal("24.197456"), new BigDecimal("91.517137"))).isEmpty();
        // Tetulia / Panchagarh (~26 km south of Siliguri across international border)
        assertThat(offline.nearby(new BigDecimal("26.4900"), new BigDecimal("88.3500"))).isEmpty();
        // Chittagong
        assertThat(offline.nearby(new BigDecimal("22.3569"), new BigDecimal("91.7832"))).isEmpty();

        // Myanmar coordinates (east of Mizoram border)
        assertThat(offline.nearby(new BigDecimal("22.5000"), new BigDecimal("93.7000"))).isEmpty();

        // Sri Lanka coordinates:
        assertThat(offline.nearby(new BigDecimal("6.9271"), new BigDecimal("79.8612"))).isEmpty();
        assertThat(offline.nearby(new BigDecimal("9.6615"), new BigDecimal("80.0255"))).isEmpty();

        // Open Indian Ocean south of mainland India (lat < 8.0)
        assertThat(offline.nearby(new BigDecimal("7.0000"), new BigDecimal("77.5000"))).isEmpty();

        // Remote sparsely populated location > 50 km from nearest bundled city
        // (e.g. Thar desert interior: 27.5°N, 71.0°E, > 100 km from Jodhpur/Bikaner)
        assertThat(offline.nearby(new BigDecimal("27.5000"), new BigDecimal("71.0000"))).isEmpty();

        // Valid Indian coordinates:
        // Bandra resolves to Mumbai
        assertThat(offline.nearby(new BigDecimal("19.0596"), new BigDecimal("72.8295")))
                .isPresent().hasValueSatisfying(s -> assertThat(s.name()).isEqualTo("Mumbai"));
        // Amritsar resolves to Amritsar
        assertThat(offline.nearby(new BigDecimal("31.6340"), new BigDecimal("74.8723")))
                .isPresent().hasValueSatisfying(s -> assertThat(s.name()).isEqualTo("Amritsar"));
        // Siliguri resolves to Siliguri
        assertThat(offline.nearby(new BigDecimal("26.7271"), new BigDecimal("88.4011")))
                .isPresent().hasValueSatisfying(s -> assertThat(s.name()).isEqualTo("Siliguri"));
        // Agartala resolves to Agartala
        assertThat(offline.nearby(new BigDecimal("23.8315"), new BigDecimal("91.2868")))
                .isPresent().hasValueSatisfying(s -> assertThat(s.name()).isEqualTo("Agartala"));
        // Lucknow, Uttar Pradesh resolves to Lucknow
        assertThat(offline.nearby(new BigDecimal("26.8467"), new BigDecimal("80.9462")))
                .isPresent().hasValueSatisfying(s -> assertThat(s.name()).isEqualTo("Lucknow"));
        // Kanpur, Uttar Pradesh resolves to Kanpur
        assertThat(offline.nearby(new BigDecimal("26.4499"), new BigDecimal("80.3319")))
                .isPresent().hasValueSatisfying(s -> assertThat(s.name()).isEqualTo("Kanpur"));
        // Gorakhpur, Uttar Pradesh resolves to Gorakhpur
        assertThat(offline.nearby(new BigDecimal("26.7606"), new BigDecimal("83.3732")))
                .isPresent().hasValueSatisfying(s -> assertThat(s.name()).isEqualTo("Gorakhpur"));
    }

    @Test
    void allBundledCityCentroidsAreWithinIndianTerritoryAndResolvable() throws Exception {
        var offline = new LocationSearchService(new LgdDistrictDirectory(), new GooglePlacesAutocomplete("", client));
        try (var reader = new java.io.BufferedReader(new java.io.InputStreamReader(
                new org.springframework.core.io.ClassPathResource("locations/india-localities.tsv").getInputStream(),
                java.nio.charset.StandardCharsets.UTF_8))) {
            String header = reader.readLine();
            assertThat(header).isNotNull();
            String line;
            int cityCount = 0;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) continue;
                String[] fields = line.split("\t", -1);
                if (!"CITY".equals(fields[2].strip())) continue;
                cityCount++;
                String cityName = fields[1].strip();
                BigDecimal lat = new BigDecimal(fields[5].strip());
                BigDecimal lon = new BigDecimal(fields[6].strip());

                var result = offline.nearby(lat, lon);
                assertThat(result).as("City '%s' at (%s, %s) must be resolvable within Indian territory", cityName, lat, lon)
                        .isPresent()
                        .hasValueSatisfying(s -> {
                            assertThat(s.type()).isEqualTo(CITY);
                            assertThat(s.name()).isNotEmpty();
                        });
            }
            assertThat(cityCount).isGreaterThanOrEqualTo(40);
        }
    }

    @Test
    void missingOrCorruptLocalitiesDatasetFailsFastWithDiagnosticException() {
        // Missing resource fails fast
        assertThatThrownBy(() -> new LgdDistrictDirectory("locations/lgd-districts.tsv", "locations/nonexistent.tsv"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Cannot load bundled Indian localities directory");

        // Header-only resource with 0 CITY entries fails fast
        assertThatThrownBy(() -> new LgdDistrictDirectory("locations/lgd-districts.tsv", "locations/header-only-localities.tsv"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Localities directory contains no valid CITY entries");

        // AREA entry without parentCity fails fast
        assertThatThrownBy(() -> new LgdDistrictDirectory("locations/lgd-districts.tsv", "locations/area-no-parent-localities.tsv"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Localities directory contains AREA without parentCity");
    }

    @Test
    void resolveFilterRejectsMismatchedTypesAndAlphanumericDistrictIds() {
        // District filter with loc-* ID must fail with BadRequestException, not NumberFormatException
        assertThatThrownBy(() -> locations.resolveFilter("loc-city-mumbai", "DISTRICT", null, null, null))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("Invalid LGD district code");

        // Numeric LGD district ID passed to CITY or AREA filter must fail with BadRequestException
        assertThatThrownBy(() -> locations.resolveFilter("157", "CITY", "Kanpur", "Uttar Pradesh", null))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("LGD district code cannot be used as a CITY filter");

        assertThatThrownBy(() -> locations.resolveFilter("157", "AREA", "Civil Lines", "Uttar Pradesh", "Kanpur"))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("LGD district code cannot be used as a AREA filter");

        // Type mismatch for local directory ID
        assertThatThrownBy(() -> locations.resolveFilter("loc-city-mumbai", "AREA", "Mumbai", "Maharashtra", "Mumbai"))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("mismatch");

        // Name mismatch for local directory ID
        assertThatThrownBy(() -> locations.resolveFilter("loc-city-mumbai", "CITY", "TamperedName", "Maharashtra", null))
                .isInstanceOf(BadRequestException.class)
                .hasMessageContaining("name mismatch");
    }

    private org.springframework.test.web.client.ResponseActions expectAutocomplete(String input, String type) {
        return server.expect(requestTo(AUTOCOMPLETE))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("X-Goog-Api-Key", "synthetic-key"))
                .andExpect(jsonPath("$.input").value(input))
                .andExpect(jsonPath("$.includedPrimaryTypes", org.hamcrest.Matchers.is(List.of(type))))
                .andExpect(jsonPath("$.includedRegionCodes", org.hamcrest.Matchers.is(List.of("in"))))
                .andExpect(jsonPath("$.languageCode").value("en"))
                .andExpect(jsonPath("$.sessionToken").value(TOKEN));
    }
}
