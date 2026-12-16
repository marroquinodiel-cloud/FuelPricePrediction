package com.example.stockmarketpro;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
@RestController
@RequestMapping("/api")
public class FuelController {
    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final Map<String,CacheItem> cache = new ConcurrentHashMap<>();
    // EIA series IDs: weekly US retail fuel prices in dollars per gallon.
    private static final Map<String,String> SERIES = Map.of(
            "REGULAR", "EMM_EPMR_PTE_NUS_DPG",
            "MIDGRADE", "EMM_EPMM_PTE_NUS_DPG",
            "PREMIUM", "EMM_EPMP_PTE_NUS_DPG",
            "DIESEL", "EMD_EPD2D_PTE_NUS_DPG");
    @Value("${EIA_API_KEY:}") private String apiKey;
    record CacheItem(long expiresAt, Map<String,Object> payload) {}
    record Point(String date, double price) {}
    @GetMapping("/forecast/{symbol}")
    public Map<String,Object>forecast(@PathVariable("symbol") String symbol, @RequestParam(name="weeks", defaultValue="5") int weeks) throws Exception{
        if(weeks<1 || weeks>10) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"weeks must be 1-10");
        Map<String,Object> snapshot = fuel(symbol);
        List<Point> points = (List<Point>)snapshot.get("points");
        try{
            Map<String,Object> result = new LinkedHashMap<>(forecastService.forecast(points.stream().map(p->new forecastService.Observation(p.date(),p.price())).toList(),weeks));
            result.put("symbol",snapshot.get("symbol"));
            result.put("source",snapshot.get("source"));
            return result;
        }catch(IllegalArgumentException e){throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,e.getMessage());}
}
@GetMapping("/fuel/{symbol}")
public Map<String,Object> fuel(@PathVariable("symbol") String symbol) throws Exception{
    symbol = symbol.toUpperCase(Locale.ROOT);
    if(!SERIES.containsKey(symbol)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Choose REGULAR, MIDGRADE, PREMIUM or DIESEL.");
    CacheItem saved = cache.get(symbol);
    if(saved!=null && saved.expiresAt()>System.currentTimeMillis()) return saved.payload();
    if(apiKey.isBlank()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"Set EIA_API_KEY to load weekly fuel prices.");
    String url = "https://api.eia.gov/v2/petroleum/pri/gnd/data/"
            + "?api_key=" + URLEncoder.encode(apiKey.trim(), StandardCharsets.UTF_8)
            + "&frequency=weekly&data%5B0%5D=value"
            + "&facets%5Bseries%5D%5B%5D=" + SERIES.get(symbol)
            + "&sort%5B0%5D%5Bcolumn%5D=period&sort%5B0%5D%5Bdirection%5D=desc"
            + "&offset=0&length=104";
    HttpRequest request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(20)).GET().build();
    HttpResponse<String> response;
    try{
        response=client.send(request,HttpResponse.BodyHandlers.ofString());
    } catch(Exception e) {
        throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "EIA provider unavailable");}
    if(response.statusCode()!=200) throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,"EIA provider returned HTTP "
            +response.statusCode());
    JsonNode root;
    try {
        root = mapper.readTree(response.body());
    } catch (Exception e) {
        throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "EIA returned unreadable data.");
    }
    JsonNode series = root.path("response").path("data");
    if(!series.isArray() || series.isEmpty())
        throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "No weekly fuel price data returned by EIA.");
    List<Point> points = new ArrayList<>();
    for (JsonNode d : series) {
        String date = d.path("period").asText();
        double price;
        try {
            LocalDate.parse(date);
            price = Double.parseDouble(d.path("value").asText());
        } catch (RuntimeException e) {
            continue; // EIA sometimes publishes missing or withheld values.
        }
        if (Double.isFinite(price) && price > 0) points.add(new Point(date, price));
    }
    if(points.isEmpty())
        throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "EIA returned no valid numeric fuel prices.");
        points.sort(Comparator.comparing(Point::date));
        Point last = points.get(points.size() - 1);
        double previous = points.size() > 1 ? points.get(points.size() - 2).price() : last.price();
        double change = last.price() - previous;
        double pct = previous == 0 ? 0 : 100 * change / previous;
        int count = Math.min(20, points.size());
        double sma = points.subList(points.size() - count, points.size()).stream().mapToDouble(Point::price).average().orElse(last.price());
        String trend = last.price() > sma * 1.01 ? "Rising" : last.price() < sma * .99 ? "Falling" : "Stable";
        String explanation = "The latest weekly price is " + (last.price() >= sma ? "above" : "below") + " the " + count + "-week simple moving average. This is a historical trend indicator, not a guaranteed forecast.";
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("symbol", symbol);
        result.put("asOf", last.date());
        result.put("currency", "USD per gallon");
        result.put("price", last.price());
        result.put("change", change);
        result.put("changePercent", pct);
        List<Point> year = points.subList(Math.max(0, points.size() - 52), points.size());
        result.put("high", year.stream().mapToDouble(Point::price).max().orElse(last.price()));
        result.put("low", year.stream().mapToDouble(Point::price).min().orElse(last.price()));
        result.put("observationCount", points.size());
        result.put("sma20", sma);
        result.put("trend", trend);
        result.put("analysis", explanation);
        result.put("points", points);
        result.put("source", "U.S. Energy Information Administration (EIA) · weekly U.S. retail averages");
        cache.put(symbol, new CacheItem(System.currentTimeMillis() + 60 * 60 * 1000, result));
        return result;
    }
}
