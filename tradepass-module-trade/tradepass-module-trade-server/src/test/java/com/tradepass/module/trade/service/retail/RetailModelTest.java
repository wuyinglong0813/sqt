package com.tradepass.module.trade.service.retail;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tradepass.framework.audit.core.AuditLogService;
import com.tradepass.framework.common.core.AuthContext;
import com.tradepass.framework.common.exception.BusinessException;
import com.tradepass.framework.common.money.TradeTaxPricing.Amounts;
import com.tradepass.module.identity.api.company.CompanyReader;
import com.tradepass.module.identity.api.company.dto.CompanyRespDTO;
import com.tradepass.module.identity.api.permission.AccessControlOperations;
import com.tradepass.module.identity.api.user.UserIdentityOperations;
import com.tradepass.support.TestIds;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.tradepass.module.trade.service.retail.RetailDtos.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RetailModelTest {
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final CompanyReader companies = mock(CompanyReader.class);
    private final UserIdentityOperations users = mock(UserIdentityOperations.class);
    private final RetailService service = new RetailService(jdbc, mock(AccessControlOperations.class), companies,
            users, mock(AuditLogService.class), new ObjectMapper());
    private Map<String, Object> savedDocument;

    @BeforeEach void setUp() {
        AuthContext.set(8L, 4L);
        TestIds.use(60L, 61L, 62L, 63L, 64L);
        var company = new CompanyRespDTO(); company.setId(4L); company.setName("本公司");
        when(companies.selectById(4L)).thenReturn(company);
        var customer = new LinkedHashMap<String, Object>(); customer.put("id", 9L); customer.put("name", "客户");
        when(jdbc.queryForList(contains("SELECT * FROM retail_customer"), eq(4L), eq(9L)))
                .thenReturn(List.of(customer));
        savedDocument = document(60L, "SALES_ORDER", "DRAFT");
        when(jdbc.queryForList(argThat(sql -> sql != null && sql.startsWith("SELECT * FROM retail_document WHERE company_id = ? AND id = ?")),
                eq(4L), eq(60L))).thenAnswer(inv -> List.of(savedDocument));
        when(jdbc.queryForObject(anyString(), eq(BigDecimal.class), anyLong(), anyLong())).thenReturn(BigDecimal.ZERO);
    }

    @AfterEach void clear() { AuthContext.clear(); TestIds.reset(); }

    @Test void retailSaleStoresModelIndependentlyOfSpecificationAndAcceptsOldRequests() {
        var request = new ItemRequest(null, "PRODUCT", "电缆", " YJV ", "3×25", "米", BigDecimal.ONE, BigDecimal.TEN, "");
        service.createDocument(9L, request("SALES_ORDER", null, request));
        verify(jdbc).update(contains("INSERT INTO retail_document_item"), anyLong(), eq(60L), eq(1),
                eq("PRODUCT"), isNull(), eq("电缆"), eq("YJV"), eq("3×25"), eq("米"),
                eq(BigDecimal.ONE), eq(BigDecimal.TEN), eq(new BigDecimal("10.00")), eq(""));
        assertThat(new ItemRequest(null, "PRODUCT", "电缆", "3×25", "米", BigDecimal.ONE, BigDecimal.TEN, "").model())
                .isEmpty();
    }

    @Test void newRetailSaleStoresTheAuthenticatedCreatorVerifiedName() {
        when(users.verifiedName(8L)).thenReturn("李制单");
        when(users.currentDisplayName()).thenReturn("微信用户");
        var item = new ItemRequest(null, "PRODUCT", "电缆", "3×25", "米", BigDecimal.ONE, BigDecimal.TEN, "");

        service.createDocument(9L, request("SALES_ORDER", null, item));

        verify(jdbc).update(contains("INSERT INTO retail_document "), eq(60L), eq(4L), eq(9L),
                eq("retail-model-test-123"), eq("LSXS-60"), eq("SALES_ORDER"), isNull(), any(),
                eq(new BigDecimal("10.00")), contains("客户"), eq("本公司"), eq("李制单"), eq("测试原因"), eq(8L));
    }

    @Test void legacyRetailSaleUsesItsRecordedCreatorAndConfirmerVerifiedNames() throws Exception {
        savedDocument.put("status", "CONFIRMED");
        savedDocument.put("created_by", 21L);
        savedDocument.put("confirmed_by", 22L);
        savedDocument.put("prepared_by_name", "微信用户");
        when(users.verifiedName(21L)).thenReturn("李制单");
        when(users.verifiedName(22L)).thenReturn("王确认");
        when(users.verifiedName(8L)).thenReturn("刘导出");

        assertThat(service.document(60L)).containsEntry("preparedByName", "李制单");
        var pdf = new ObjectMapper().readTree(service.pdfDocument(60L).getContent());

        assertThat(pdf.path("preparedByName").asText()).isEqualTo("李制单");
        assertThat(pdf.path("reviewedByName").asText()).isEqualTo("王确认");
    }

    @Test void draftRetailSaleDoesNotShowAReviewer() throws Exception {
        savedDocument.put("created_by", 21L);
        savedDocument.put("confirmed_by", 22L);
        when(users.verifiedName(21L)).thenReturn("李制单");
        when(users.verifiedName(22L)).thenReturn("王确认");

        var pdf = new ObjectMapper().readTree(service.pdfDocument(60L).getContent());

        assertThat(pdf.path("preparedByName").asText()).isEqualTo("李制单");
        assertThat(pdf.path("reviewedByName").asText("")).isEmpty();
    }

    @Test void returnAlwaysInheritsTheOriginalModelInsteadOfAcceptingAnOverriddenModel() {
        var original = document(19L, "SALES_ORDER", "CONFIRMED");
        when(jdbc.queryForList(argThat(sql -> sql != null && sql.startsWith("SELECT * FROM retail_document WHERE company_id = ? AND id = ?")),
                eq(4L), eq(19L))).thenReturn(List.of(original));
        when(jdbc.queryForList(argThat(sql -> sql != null && sql.contains("FROM retail_document_item WHERE document_id")), eq(19L)))
                .thenReturn(List.of(item(21L, "YJV")));
        savedDocument = document(60L, "RETURN_ORDER", "DRAFT");
        var forged = new ItemRequest(21L, "PRODUCT", "其他商品", "YJLV", "错误规格", "吨", BigDecimal.ONE, BigDecimal.ZERO, "");
        service.createDocument(9L, request("RETURN_ORDER", 19L, forged));
        verify(jdbc).update(contains("INSERT INTO retail_document_item"), anyLong(), eq(60L), eq(1),
                eq("PRODUCT"), eq(21L), eq("电缆"), eq("YJV"), eq("3×25"), eq("米"),
                eq(BigDecimal.ONE), eq(BigDecimal.TEN), eq(new BigDecimal("10.00")), eq(""));
    }

    @Test void retailStockMatchesTheSelectedModelAndKeepsItInTheGeneratedDocument() throws Exception {
        savedDocument.put("status", "CONFIRMED");
        when(jdbc.queryForList(argThat(sql -> sql != null && sql.contains("FROM retail_document_item WHERE document_id")), eq(60L)))
                .thenAnswer(inv -> List.of(item(61L, "YJV")));
        when(jdbc.queryForList(contains("FROM warehouse"), eq(9L), eq(4L)))
                .thenReturn(List.of(Map.of("id", 9L)));
        when(jdbc.queryForList(contains("FROM inventory_product"), eq(Long.class), eq(4L), eq("电缆"), eq("3×25"), eq("米"), eq("YJV")))
                .thenReturn(List.of(77L));
        when(jdbc.queryForMap(contains("FROM inventory_balance"), eq(4L), eq(9L), eq(77L)))
                .thenReturn(Map.of("quantity", new BigDecimal("5"), "unit_price", BigDecimal.TEN, "inventory_amount", new BigDecimal("50")));

        var result = service.processStock(60L, 9L);
        assertThat((List<?>) result.get("items")).singleElement().satisfies(row ->
                assertThat(((Map<?, ?>) row).get("model")).isEqualTo("YJV"));
        verify(jdbc).update(contains("UPDATE inventory_balance"), eq(new BigDecimal("4")), eq(new BigDecimal("10.000000")),
                eq(new BigDecimal("40.00")), eq(4L), eq(9L), eq(77L));
        var content = new ObjectMapper().readTree(service.pdfDocument(60L).getContent());
        assertThat(content.path("columns").get(2).asText()).isEqualTo("型号");
        assertThat(content.path("rows").get(0).get(2).asText()).isEqualTo("YJV");
        assertThat(content.path("rows").get(0).get(3).asText()).isEqualTo("3×25");
    }

    @Test void purchaseDocumentUsesTheSupplierAndCanOnlyBeCreatedInItsOwnDirection() throws Exception {
        var item = new ItemRequest(null, "PRODUCT", "电缆", "YJV", "3×25", "米", BigDecimal.ONE, BigDecimal.TEN, "");
        assertThatThrownBy(() -> service.createDocument(9L, request("PURCHASE_ORDER", null, item)))
                .isInstanceOf(BusinessException.class).hasMessageContaining("不匹配");

        when(jdbc.queryForList(contains("SELECT * FROM retail_customer"), eq(4L), eq(9L)))
                .thenReturn(List.of(Map.of("id", 9L, "name", "供应商", "direction", "PURCHASE")));
        savedDocument = document(60L, "PURCHASE_ORDER", "DRAFT");
        assertThat(service.createDocument(9L, request("PURCHASE_ORDER", null, item)))
                .containsEntry("direction", "PURCHASE");
        verify(jdbc).update(contains("INSERT INTO retail_document "), eq(60L), eq(4L), eq(9L),
                eq("retail-model-test-123"), eq("LCCG-60"), eq("PURCHASE_ORDER"), isNull(), any(),
                eq(new BigDecimal("10.00")), contains("供应商"), eq("本公司"), isNull(), eq("测试原因"), eq(8L));

        var pdfDocument = service.pdfDocument(60L);
        assertThat(pdfDocument.getSourceType()).isEqualTo("QUICK_PURCHASE");
        assertThat(new ObjectMapper().readTree(pdfDocument.getContent()).path("title").asText()).isEqualTo("零采采购单");
    }

    @Test void purchaseStockUsesThePurchasePriceAndDoesNotReceiveTwice() {
        savedDocument = document(60L, "PURCHASE_ORDER", "CONFIRMED");
        when(jdbc.queryForList(contains("FROM retail_document_item WHERE document_id"), eq(60L)))
                .thenAnswer(inv -> List.of(item(61L, "YJV")));
        stubStock(new BigDecimal("2"), new BigDecimal("20.00"), new BigDecimal("40.00"));
        when(jdbc.update(contains("UPDATE retail_document SET warehouse_id"), eq(9L), eq(60L), eq(4L)))
                .thenAnswer(inv -> {
                    savedDocument.put("stock_processed_at", "done");
                    return 1;
                });

        assertThat(service.processStock(60L, 9L)).containsEntry("stockProcessed", true);
        assertThat(service.processStock(60L, 9L)).containsEntry("stockProcessed", true);

        verify(jdbc).update(contains("UPDATE inventory_balance"), eq(new BigDecimal("3")), eq(new BigDecimal("16.666667")),
                eq(new BigDecimal("50.00")), eq(4L), eq(9L), eq(77L));
        verify(jdbc).update(contains("INSERT INTO inventory_transaction"), anyLong(), eq(4L), eq(9L), eq(77L),
                eq("QUICK_PURCHASE"), eq(60L), eq(BigDecimal.ONE), eq(new BigDecimal("3")), eq(8L));
    }

    @Test void quickPurchaseStoresCanonicalTaxPricingAndGrossPayable() throws Exception {
        when(jdbc.queryForList(contains("SELECT * FROM retail_customer"), eq(4L), eq(9L)))
                .thenReturn(List.of(Map.of("id", 9L, "name", "供应商", "direction", "PURCHASE")));
        savedDocument = document(60L, "PURCHASE_ORDER", "DRAFT");
        var item = new ItemRequest(null, "PRODUCT", "电缆", "YJV", "3×25", "米",
                new BigDecimal("100"), new BigDecimal("120"), "");
        var pricing = Map.of("version", 1, "basis", "NET", "grossAmount", "0",
                "lines", List.of(Map.of("rowIndex", 0, "lineType", "PRODUCT", "taxTreatment", "TAXABLE", "taxRate", "13")));
        service.createDocument(9L, new DocumentRequest("retail-model-test-123", "PURCHASE_ORDER", null,
                "2026-10-26", "", List.of(item), pricing));

        var snapshot = ArgumentCaptor.forClass(String.class);
        verify(jdbc).update(contains("UPDATE retail_document SET tax_pricing"), snapshot.capture(), eq(60L), eq(4L));
        var result = new ObjectMapper().readTree(snapshot.getValue());
        assertThat(result.path("grossAmount").asText()).isEqualTo("13560.00");
        assertThat(result.path("taxAmount").asText()).isEqualTo("1560.00");
        assertThat(result.at("/lines/0/quoteUnitPrice").asText()).isEqualTo("120");
        verify(jdbc).update(contains("INSERT INTO retail_document_item"), anyLong(), eq(60L), eq(1),
                eq("PRODUCT"), isNull(), eq("电缆"), eq("YJV"), eq("3×25"), eq("米"),
                eq(new BigDecimal("100")), eq(new BigDecimal("120")), eq(new BigDecimal("13560.00")), eq(""));
    }

    @Test void quickPurchaseSubtractsConfirmedDeductionFromWarehouseCost() throws Exception {
        savedDocument = document(60L, "PURCHASE_ORDER", "CONFIRMED");
        savedDocument.put("tax_pricing", """
                {"version":1,"basis":"GROSS","netAmount":"100.00","taxAmount":"13.00","grossAmount":"113.00","lines":[
                  {"rowIndex":0,"lineType":"PRODUCT","lineId":"PRODUCT:0","taxTreatment":"TAXABLE","taxRate":"13",
                   "quantity":"1","quoteUnitPrice":"113","netAmount":"100.00","taxAmount":"13.00","grossAmount":"113.00"}]}
                """);
        when(jdbc.queryForList(contains("FROM retail_document_item WHERE document_id"), eq(60L)))
                .thenAnswer(inv -> {
                    var item = item(61L, "YJV");
                    item.put("unitPrice", new BigDecimal("113"));
                    item.put("amount", new BigDecimal("113.00"));
                    return List.of(item);
                });
        stubStock(new BigDecimal("2"), new BigDecimal("20.00"), new BigDecimal("40.00"));

        service.processStock(60L, 9L, List.of(Map.of("rowIndex", 0, "status", "CONFIRMED", "deductibleAmount", "13")));

        verify(jdbc).update(contains("UPDATE inventory_balance"), eq(new BigDecimal("3")),
                eq(new BigDecimal("46.666667")), eq(new BigDecimal("140.00")), eq(4L), eq(9L), eq(77L));
        var costs = ArgumentCaptor.forClass(String.class);
        verify(jdbc).update(contains("UPDATE retail_document SET purchase_tax_costs"), costs.capture(), eq(60L), eq(4L));
        var cost = new ObjectMapper().readTree(costs.getValue()).get(0);
        assertThat(cost.path("costAmount").asText()).isEqualTo("100.00");
        assertThat(cost.path("deductibleAmount").asText()).isEqualTo("13");
        assertThat(cost.path("status").asText()).isEqualTo("CONFIRMED");
    }

    @Test void quickPurchaseRefundAllocatesGrossAndCapsNetAndTax() {
        Amounts available = new Amounts(new BigDecimal("0.01"), new BigDecimal("0.01"), new BigDecimal("0.02"));
        var first = RetailTaxPricing.refund(available, BigDecimal.ONE, BigDecimal.valueOf(2));
        assertThat(first.grossAmount()).isEqualByComparingTo("0.01");
        assertThat(first.taxAmount()).isEqualByComparingTo("0.01");
        Amounts remaining = new Amounts(new BigDecimal("0.01"), new BigDecimal("0.00"), new BigDecimal("0.01"));
        assertThat(RetailTaxPricing.refund(remaining, BigDecimal.ONE, BigDecimal.ONE)).isEqualTo(remaining);
    }

    @Test void purchaseReturnRequiresReceiptAndDeductsInventoryAtWeightedCost() {
        savedDocument = document(60L, "PURCHASE_RETURN_ORDER", "CONFIRMED");
        when(jdbc.queryForList(contains("FROM retail_document_item WHERE document_id"), eq(60L)))
                .thenAnswer(inv -> {
                    var returned = item(61L, "YJV");
                    returned.put("originalItemId", 21L);
                    return List.of(returned);
                });
        stubStock(new BigDecimal("4"), new BigDecimal("20.00"), new BigDecimal("80.00"));
        var originalCost = new LinkedHashMap<String, Object>();
        originalCost.put("inventory_unit_cost", null);
        when(jdbc.queryForList(contains("SELECT inventory_unit_cost FROM retail_document_item"), eq(21L)))
                .thenReturn(List.of(originalCost));

        assertThatThrownBy(() -> service.processStock(60L, 9L))
                .isInstanceOf(BusinessException.class).hasMessageContaining("先完成原采购单入库");
        originalCost.put("inventory_unit_cost", BigDecimal.TEN);
        service.processStock(60L, 9L);

        verify(jdbc).update(contains("UPDATE inventory_balance"), eq(new BigDecimal("3")), eq(new BigDecimal("20.000000")),
                eq(new BigDecimal("60.00")), eq(4L), eq(9L), eq(77L));
        verify(jdbc).update(contains("INSERT INTO inventory_transaction"), anyLong(), eq(4L), eq(9L), eq(77L),
                eq("QUICK_PURCHASE_RETURN"), eq(60L), eq(BigDecimal.ONE.negate()), eq(new BigDecimal("3")), eq(8L));
    }

    private void stubStock(BigDecimal quantity, BigDecimal unitPrice, BigDecimal amount) {
        when(jdbc.queryForList(contains("FROM warehouse"), eq(9L), eq(4L)))
                .thenReturn(List.of(Map.of("id", 9L)));
        when(jdbc.queryForList(contains("FROM inventory_product"), eq(Long.class), eq(4L),
                eq("电缆"), eq("3×25"), eq("米"), eq("YJV"))).thenReturn(List.of(77L));
        when(jdbc.queryForMap(contains("FROM inventory_balance"), eq(4L), eq(9L), eq(77L)))
                .thenReturn(Map.of("quantity", quantity, "unit_price", unitPrice, "inventory_amount", amount));
    }

    private DocumentRequest request(String type, Long original, ItemRequest item) {
        return new DocumentRequest("retail-model-test-123", type, original, "2026-10-26", "测试原因", List.of(item));
    }

    private Map<String, Object> document(long id, String type, String status) {
        var result = new LinkedHashMap<String, Object>();
        result.put("id", id); result.put("customer_id", 9L); result.put("document_type", type);
        result.put("status", status); result.put("document_no", "LS-" + id); result.put("customer_snapshot", "{\"name\":\"客户\"}");
        return result;
    }

    private Map<String, Object> item(long id, String model) {
        var result = new LinkedHashMap<String, Object>();
        result.put("id", id); result.put("lineType", "PRODUCT"); result.put("productName", "电缆");
        result.put("model", model); result.put("specification", "3×25"); result.put("baseUnit", "米");
        result.put("quantity", BigDecimal.ONE); result.put("unitPrice", BigDecimal.TEN); result.put("amount", BigDecimal.TEN); result.put("remark", "");
        return result;
    }
}
