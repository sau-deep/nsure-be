package com.nsure.portfolio;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** NS-SH02-001/002/003, NS-SH03-002/005/006, NS-SH05-005: product controls beside the release workflow. */
@RestController
@RequestMapping("/portfolio")
public class ProductControlsController {

    private final ProductControls controls;
    private final ProductRelease release;

    public ProductControlsController(ProductControls controls, ProductRelease release) {
        this.controls = controls;
        this.release = release;
    }

    @GetMapping("/product-settings")
    public List<Map<String, Object>> settings() {
        return controls.settingCatalogue();
    }

    @GetMapping("/formulas")
    public List<Map<String, Object>> formulas() {
        return controls.formulas();
    }

    /** {formulaCode, expression} */
    @PostMapping("/formulas")
    public Map<String, Object> proposeFormula(@RequestBody JsonNode body) {
        return controls.proposeFormula(body);
    }

    @PostMapping("/formulas/{code}/versions/{version}/approve")
    public Map<String, Object> approveFormula(@PathVariable String code, @PathVariable int version) {
        return controls.approveFormula(code, version);
    }

    @GetMapping("/product-configs/{ref}/signoffs")
    public List<Map<String, Object>> signOffs(@PathVariable String ref) {
        return controls.signOffs(ref);
    }

    /** {function FINANCE|LEGAL|COMMERCIAL, decision APPROVED|REJECTED, note} */
    @PostMapping("/product-configs/{ref}/signoffs")
    public List<Map<String, Object>> signOff(@PathVariable String ref, @RequestBody JsonNode body) {
        return release.signOff(ref, body);
    }

    /** NS-03: required, given and outstanding sign-offs, who may still give them, blockers and allowed actions. */
    @GetMapping("/product-configs/{ref}/signoff-status")
    public ReleaseSignOffControl.Status signOffStatus(@PathVariable String ref) {
        return release.signOffStatus(ref);
    }

    /** NS-03: which functions sign off releases, by product or domain, with every proposed and decided version. */
    @GetMapping("/signoff-policies")
    public List<Map<String, Object>> signOffPolicies() {
        return release.signOffPolicies();
    }

    /** {scopeType PRODUCT|DOMAIN|DEFAULT, scopeValue, functions [..], reason}: waits for a second person. */
    @PostMapping("/signoff-policies")
    public Map<String, Object> proposeSignOffPolicy(@RequestBody JsonNode body) {
        return release.proposeSignOffPolicy(body);
    }

    /** {approve true|false, note}: someone other than the proposer. */
    @PostMapping("/signoff-policies/{id}/decision")
    public Map<String, Object> decideSignOffPolicy(@PathVariable long id, @RequestBody JsonNode body) {
        return release.decideSignOffPolicy(id, body);
    }

    @GetMapping("/price-components")
    public List<Map<String, Object>> priceComponents(@RequestParam(required = false) String product) {
        return controls.priceComponents(product);
    }

    @PutMapping("/price-components")
    public Map<String, Object> savePriceComponent(@RequestBody JsonNode body) {
        return controls.savePriceComponent(body);
    }

    @DeleteMapping("/price-components/{id}")
    public Map<String, Object> endPriceComponent(@PathVariable long id) {
        return controls.endPriceComponent(id);
    }

    @GetMapping("/claim-limits")
    public List<Map<String, Object>> claimLimits(@RequestParam(required = false) String product) {
        return controls.claimLimits(product);
    }

    @PutMapping("/claim-limits")
    public Map<String, Object> saveClaimLimit(@RequestBody JsonNode body) {
        return controls.saveClaimLimit(body);
    }

    @GetMapping("/calculation-traces")
    public List<Map<String, Object>> traces(@RequestParam(required = false) String subjectRef) {
        return controls.traces(subjectRef);
    }

    @PostMapping("/calculation-traces/{ref}/replay")
    public Map<String, Object> replay(@PathVariable String ref) {
        return controls.replay(ref);
    }

    @GetMapping("/golden-vectors")
    public List<ProductControls.Vector> goldenVectors() {
        return ProductControls.goldenVectors();
    }
}
