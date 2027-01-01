package com.tradepass.module.trade.service.retail;

import com.tradepass.module.trade.dal.mysql.order.SalesPeriod;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.tradepass.framework.audit.core.AuditLogService;
import com.tradepass.framework.mybatis.core.ApplicationIds;
import com.tradepass.framework.common.core.AuthContext;
import com.tradepass.framework.common.exception.BusinessException;
import com.tradepass.framework.common.money.TradeTaxPricing.Amounts;
import com.tradepass.framework.common.money.TradeTaxPricing.Basis;
import com.tradepass.framework.common.pojo.PagePayload;
import com.tradepass.module.identity.api.company.CompanyReader;
import com.tradepass.module.identity.api.permission.AccessControlOperations;
import com.tradepass.module.identity.api.user.UserIdentityOperations;
import com.tradepass.module.trade.dal.dataobject.document.BusinessDocumentDO;
import com.tradepass.module.trade.service.document.DocumentTaxPricing;
import com.tradepass.module.trade.service.document.DocumentTaxPricing.Line;
import com.tradepass.module.trade.service.document.DocumentTaxPricing.Snapshot;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.*;
import static com.tradepass.module.trade.service.retail.RetailDtos.*;

@Service
public class RetailService {
    private final JdbcTemplate jdbc;
    private final AccessControlOperations access;
    private final CompanyReader companies;
    private final UserIdentityOperations users;
    private final AuditLogService audit;
    private final ObjectMapper json;
    public RetailService(JdbcTemplate jdbc, AccessControlOperations access, CompanyReader companies,
                         UserIdentityOperations users, AuditLogService audit, ObjectMapper json) {
        this.jdbc = jdbc; this.access = access; this.companies = companies;
        this.users = users; this.audit = audit; this.json = json;
    }

    public Map<String, Object> customers(int page, int size, String direction) {
        long cid = readCompany();
        direction = customerDirection(direction);
        boolean purchase = "PURCHASE".equals(direction);
        page = Math.max(1, page); size = Math.max(1, Math.min(100, size));
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM retail_customer WHERE company_id = ? AND direction = ?",
                Long.class, cid, direction);
        var rows = jdbc.queryForList("""
                SELECT c.*, COALESCE(t.sales_amount, 0) AS sales_amount,
                       COALESCE(t.return_amount, 0) AS return_amount, COALESCE(t.sales_count, 0) AS sales_count
                FROM retail_customer c LEFT JOIN (
                    SELECT customer_id,
                        SUM(CASE WHEN document_type = ? THEN amount ELSE 0 END) AS sales_amount,
                        SUM(CASE WHEN document_type = ? THEN amount ELSE 0 END) AS return_amount,
                        SUM(CASE WHEN document_type = ? THEN 1 ELSE 0 END) AS sales_count
                    FROM retail_document WHERE company_id = ? AND status = 'CONFIRMED' GROUP BY customer_id
                ) t ON t.customer_id = c.id WHERE c.company_id = ? AND c.direction = ?
                ORDER BY sales_amount DESC, c.created_at DESC, c.id DESC LIMIT ? OFFSET ?
                """, orderType(purchase), returnType(purchase), orderType(purchase), cid, cid, direction,
                size, (long) (page - 1) * size);
        var result = new LinkedHashMap<String, Object>();
        result.put("items", rows.stream().map(this::customerView).toList());
        result.put("total", total); result.put("hasMore", (long) page * size < Objects.requireNonNull(total));
        result.put("canCreate", access.hasPermission(cid, "order_create"));
        return result;
    }

    public Map<String, Object> customer(Long id) {
        long cid = readCompany();
        var row = requireCustomer(cid, id, false);
        boolean purchase = "PURCHASE".equals(row.get("direction"));
        var totals = jdbc.queryForMap("""
                SELECT COALESCE(SUM(CASE WHEN document_type = ? THEN amount ELSE 0 END), 0) AS sales_amount,
                       COALESCE(SUM(CASE WHEN document_type = ? THEN amount ELSE 0 END), 0) AS return_amount,
                       COALESCE(SUM(CASE WHEN document_type = ? THEN 1 ELSE 0 END), 0) AS sales_count
                FROM retail_document WHERE company_id = ? AND customer_id = ? AND status = 'CONFIRMED'
                """, orderType(purchase), returnType(purchase), orderType(purchase), cid, id);
        row.putAll(totals);
        var result = customerView(row);
        result.put("canEdit", access.hasPermission(cid, "order_create"));
        result.put("canManageStock", access.hasPermission(cid, "inventory_receive"));
        return result;
    }

    @Transactional
    public Map<String, Object> saveCustomer(Long id, CustomerRequest request) {
        return saveCustomer(id, request, "SALE");
    }

    @Transactional
    public Map<String, Object> saveCustomer(Long id, CustomerRequest request, String direction) {
        long cid = writeCompany();
        direction = id == null ? customerDirection(direction) : String.valueOf(requireCustomer(cid, id, true).get("direction"));
        boolean purchase = "PURCHASE".equals(direction);
        String party = purchase ? "供应商" : "客户";
        String type = text(request.customerType(), 32, party + "类型");
        if (!List.of("COMPANY", "INDIVIDUAL_BUSINESS", "PERSON").contains(type))
            throw new BusinessException("请选择企业、个体工商户或个人");
        String name = required(request.name(), 128, party + "名称");
        String contact = text(request.contact(), 64, "联系人"), phone = text(request.phone(), 64, "联系电话");
        String address = text(request.address(), 256, purchase ? "地址" : "收货地址");
        String invoice = text(request.invoiceTitle(), 128, "开票抬头");
        String tax = text(request.taxNo(), 64, "税号"), remark = text(request.remark(), 500, "备注");
        if (id == null) {
            id = ApplicationIds.next();
            jdbc.update("""
                    INSERT INTO retail_customer (id, company_id, direction, customer_type, name, contact, phone, address,
                        invoice_title, tax_no, remark, created_by) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, id, cid, direction, type, name, contact, phone, address, invoice, tax, remark, AuthContext.userId());
        } else {
            jdbc.update("""
                    UPDATE retail_customer SET customer_type = ?, name = ?, contact = ?, phone = ?, address = ?,
                        invoice_title = ?, tax_no = ?, remark = ?, updated_at = CURRENT_TIMESTAMP
                    WHERE id = ? AND company_id = ?
                    """, type, name, contact, phone, address, invoice, tax, remark, id, cid);
        }
        audit.log(cid, purchase ? "QUICK_PURCHASE_SUPPLIER" : "RETAIL_CUSTOMER", id, "SAVE",
                "保存" + (purchase ? "零采供应商 " : "零售客户 ") + name);
        return customer(id);
    }

    public PagePayload<Map<String, Object>> documents(Long customerId, String type, String status, int page, int size) {
        long cid = readCompany();
        var customer = requireCustomer(cid, customerId, false);
        String direction = String.valueOf(customer.get("direction"));
        type = type == null ? orderType("PURCHASE".equals(direction)) : documentType(type);
        if (!documentDirection(type).equals(direction)) throw new BusinessException("单据类型与往来方不匹配");
        if (status != null && !status.isBlank() && !List.of("DRAFT", "CONFIRMED").contains(status))
            throw new BusinessException("单据状态不正确");
        page = Math.max(1, page); size = Math.max(1, Math.min(100, size));
        String filter = " WHERE company_id = ? AND customer_id = ? AND document_type = ?";
        List<Object> args = new ArrayList<>(List.of(cid, customerId, type));
        if (status != null && !status.isBlank()) { filter += " AND status = ?"; args.add(status); }
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM retail_document" + filter, Long.class, args.toArray());
        args.add(size); args.add((long) (page - 1) * size);
        var rows = jdbc.queryForList("SELECT * FROM retail_document" + filter
                + " ORDER BY order_date DESC, id DESC LIMIT ? OFFSET ?", args.toArray());
        return PagePayload.of(rows.stream().map(this::documentView).toList(), total == null ? 0 : total, page, size);
    }

    public Map<String, Object> document(Long id) {
        long cid = readCompany();
        var row = requireDocument(cid, id, false);
        String type = String.valueOf(row.get("document_type"));
        var result = documentView(row);
        var itemRows = items(id);
        JsonNode pricingNode = storedJson(row.get("tax_pricing"));
        Snapshot pricing = DocumentTaxPricing.read(pricingNode);
        if (pricing != null) result.put("taxPricing", pricingNode);
        if (row.get("purchase_tax_costs") != null && (access.hasPermission(cid, "inventory_view")
                || access.hasPermission(cid, "inventory_receive"))) {
            result.put("purchaseTaxCosts", storedJson(row.get("purchase_tax_costs")));
        }
        for (int index = 0; index < itemRows.size(); index++) {
            var item = itemRows.get(index);
            long itemId = number(item.get("id"));
            BigDecimal returned = returnedQuantity(itemId, null);
            item.put("returnedQuantity", returned.toPlainString());
            item.put("returnedAmount", returnedAmount(itemId, null).toPlainString());
            item.put("returnableQuantity", decimal(item.get("quantity")).subtract(returned).toPlainString());
            BigDecimal quotedAmount = quoteAmount(item, pricing, index);
            item.put("roundingAdjustment", quotedAmount.subtract(decimal(item.get("quantity"))
                    .multiply(decimal(item.get("unitPrice"))).setScale(2, RoundingMode.HALF_UP)).toPlainString());
        }
        result.put("items", itemRows);
        result.put("customer", decode(String.valueOf(row.get("customer_snapshot"))));
        result.put("companyName", row.get("company_name"));
        if ("SALES_ORDER".equals(type)) {
            Object createdBy = row.get("created_by");
            Object confirmedBy = "CONFIRMED".equals(row.get("status")) ? row.get("confirmed_by") : null;
            String preparedByName = verifiedName(createdBy);
            result.put("preparedByName", preparedByName);
            result.put("reviewedByName", Objects.equals(createdBy, confirmedBy)
                    ? preparedByName : verifiedName(confirmedBy));
        } else {
            result.put("preparedByName", row.get("prepared_by_name"));
        }
        result.put("remark", row.get("remark"));
        result.put("canEdit", "DRAFT".equals(row.get("status")) && access.hasPermission(cid, "order_create"));
        result.put("canProcessStock", "CONFIRMED".equals(row.get("status"))
                && row.get("stock_processed_at") == null && access.hasPermission(cid, "inventory_receive"));
        result.put("canCreateReturn", "CONFIRMED".equals(row.get("status")) && !isReturn(type)
                && access.hasPermission(cid, "order_create") && itemRows.stream().anyMatch(i -> decimal(i.get("returnableQuantity")).signum() > 0));
        if (row.get("original_document_id") != null) {
            var original = requireDocument(cid, number(row.get("original_document_id")), false);
            result.put("originalDocumentNo", original.get("document_no"));
        }
        return result;
    }

    @Transactional
    public Map<String, Object> createDocument(Long customerId, DocumentRequest request) {
        long cid = writeCompany();
        var customer = requireCustomer(cid, customerId, true);
        String requestId = required(request.requestId(), 64, "请求标识");
        if (!requestId.matches("[a-zA-Z0-9-]{16,64}")) throw new BusinessException("请求标识无效，请重新打开开单页面");
        String type = documentType(request.documentType());
        if (!documentDirection(type).equals(customer.getOrDefault("direction", "SALE"))) {
            throw new BusinessException("单据类型与往来方不匹配");
        }
        var existing = jdbc.queryForList("SELECT * FROM retail_document WHERE company_id = ? AND request_id = ?", cid, requestId);
        if (!existing.isEmpty()) {
            var row = existing.get(0);
            if (number(row.get("customer_id")) != customerId || !type.equals(row.get("document_type")))
                throw new BusinessException("请求标识已被其他单据使用");
            // A lost create response must not cause a later edited form to confirm stale prices.
            return "DRAFT".equals(row.get("status")) ? updateDraft(number(row.get("id")), request)
                    : document(number(row.get("id")));
        }
        var normalized = normalizeItems(cid, customerId, type, request, null);
        long id = ApplicationIds.next();
        var company = companies.selectById(cid);
        if (company == null) throw new BusinessException("当前企业不存在");
        long createdBy = AuthContext.userId();
        String preparedByName = "SALES_ORDER".equals(type) ? verifiedName(createdBy) : users.currentDisplayName();
        jdbc.update("""
                INSERT INTO retail_document (id, company_id, customer_id, request_id, document_no, document_type,
                    original_document_id, order_date, amount, customer_snapshot, company_name, prepared_by_name, remark, created_by)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, id, cid, customerId, requestId, documentNumberPrefix(type) + id,
                type, isReturn(type) ? request.originalDocumentId() : null, date(request.orderDate()),
                total(normalized.items()), encode(customerView(customer)), company.getName(), preparedByName,
                text(request.remark(), 500, "备注"), createdBy);
        savePricing(cid, id, normalized.pricing());
        insertItems(id, normalized.items());
        audit.log(cid, auditType(type), id, "CREATE", "创建" + businessLabel(type) + label(type) + "草稿");
        return document(id);
    }

    @Transactional
    public Map<String, Object> updateDraft(Long id, DocumentRequest request) {
        long cid = writeCompany(); var row = requireDocument(cid, id, true);
        if (!"DRAFT".equals(row.get("status"))) throw new BusinessException("只有草稿可以修改");
        if (!Objects.equals(request.documentType(), row.get("document_type"))) throw new BusinessException("不能修改单据类型");
        var normalized = normalizeItems(cid, number(row.get("customer_id")), request.documentType(), request, id);
        if (normalized.pricing() == null && row.get("tax_pricing") != null) {
            throw new BusinessException("单据已记录价税明细，请填写价税明细后再保存");
        }
        jdbc.update("""
                UPDATE retail_document SET order_date = ?, amount = ?, remark = ?, original_document_id = ?, customer_snapshot = ?,
                    updated_at = CURRENT_TIMESTAMP WHERE id = ? AND company_id = ?
                """, date(request.orderDate()), total(normalized.items()), text(request.remark(), 500, "备注"),
                isReturn(request.documentType()) ? request.originalDocumentId() : null,
                encode(customerView(requireCustomer(cid, number(row.get("customer_id")), false))), id, cid);
        jdbc.update("DELETE FROM retail_document_item WHERE document_id = ?", id);
        savePricing(cid, id, normalized.pricing());
        insertItems(id, normalized.items());
        audit.log(cid, auditType(request.documentType()), id, "UPDATE",
                "修改" + businessLabel(request.documentType()) + "单据草稿");
        return document(id);
    }

    @Transactional
    public Map<String, Object> confirm(Long id, Long warehouseId) {
        return confirm(id, warehouseId, null);
    }

    @Transactional
    public Map<String, Object> confirm(Long id, Long warehouseId, Object taxDeductions) {
        long cid = writeCompany(); var row = requireDocument(cid, id, true);
        if ("CONFIRMED".equals(row.get("status"))) return document(id);
        if (!"DRAFT".equals(row.get("status"))) throw new BusinessException("当前单据不能确认");
        String type = String.valueOf(row.get("document_type"));
        if (isReturn(type)) validateCurrentRefund(cid, id, row, type);
        if (warehouseId != null) processStock(cid, row, warehouseId, taxDeductions);
        else if (taxDeductions != null) throw new BusinessException("请先选择入库仓库");
        jdbc.update("""
                UPDATE retail_document SET status = 'CONFIRMED', confirmed_by = ?, confirmed_at = CURRENT_TIMESTAMP,
                    updated_at = CURRENT_TIMESTAMP WHERE id = ? AND company_id = ?
                """, AuthContext.userId(), id, cid);
        audit.log(cid, auditType(type), id, "CONFIRM", "本公司确认" + businessLabel(type) + label(type));
        return document(id);
    }

    @Transactional
    public Map<String, Object> processStock(Long id, Long warehouseId) {
        return processStock(id, warehouseId, null);
    }

    @Transactional
    public Map<String, Object> processStock(Long id, Long warehouseId, Object taxDeductions) {
        long cid = readCompany(); var row = requireDocument(cid, id, true);
        if (!"CONFIRMED".equals(row.get("status"))) throw new BusinessException("请先确认单据");
        processStock(cid, row, warehouseId, taxDeductions);
        return document(id);
    }

    @Transactional
    public String deleteDraft(Long id) {
        long cid = writeCompany(); var row = requireDocument(cid, id, true);
        if (!"DRAFT".equals(row.get("status"))) throw new BusinessException("已生效单据不能删除");
        jdbc.update("DELETE FROM retail_document_item WHERE document_id = ?", id);
        jdbc.update("DELETE FROM retail_document WHERE id = ? AND company_id = ?", id, cid);
        String type = String.valueOf(row.get("document_type"));
        audit.log(cid, auditType(type), id, "DELETE", "删除" + businessLabel(type) + "单据草稿");
        return "草稿已删除";
    }

    public Map<String, Object> summary(long companyId, String period) {
        return summary(companyId, SalesPeriod.resolve(period), false);
    }

    public Map<String, Object> purchaseSummary(long companyId, String period) {
        return summary(companyId, SalesPeriod.resolve(period), true);
    }

    public Map<String, Object> summary(long companyId, SalesPeriod period) {
        return summary(companyId, period, false);
    }

    public Map<String, Object> purchaseSummary(long companyId, SalesPeriod period) {
        return summary(companyId, period, true);
    }

    private Map<String, Object> summary(long companyId, SalesPeriod period, boolean purchase) {
        access.resolveCompanyId(String.valueOf(companyId));
        var row = jdbc.queryForMap("""
                SELECT COALESCE(SUM(CASE WHEN document_type = ? THEN amount ELSE 0 END), 0) AS orderAmount,
                       COALESCE(SUM(CASE WHEN document_type = ? THEN amount ELSE 0 END), 0) AS returnAmount,
                       COALESCE(SUM(CASE WHEN document_type = ? THEN 1 ELSE 0 END), 0) AS orderCount
                FROM retail_document WHERE company_id = ? AND status = 'CONFIRMED' AND order_date >= ? AND order_date < ?
                    AND document_type IN (?, ?)
                """, orderType(purchase), returnType(purchase), orderType(purchase), companyId, period.start(), period.end(),
                orderType(purchase), returnType(purchase));
        row.put(purchase ? "purchaseAmount" : "salesAmount", row.remove("orderAmount"));
        row.put(purchase ? "purchaseOrderCount" : "salesOrderCount", row.remove("orderCount"));
        row.put(purchase ? "supplierCount" : "customerCount",
                jdbc.queryForObject("SELECT COUNT(*) FROM retail_customer WHERE company_id = ? AND direction = ?",
                        Long.class, companyId, purchase ? "PURCHASE" : "SALE"));
        return row;
    }

    public BusinessDocumentDO pdfDocument(Long id) {
        var detail = document(id);
        var customer = (Map<?, ?>) detail.get("customer");
        String type = String.valueOf(detail.get("documentType"));
        List<List<String>> rows = new ArrayList<>(); int index = 1;
        @SuppressWarnings("unchecked")
        var itemRows = (List<Map<String, Object>>) detail.get("items");
        for (var item : itemRows) rows.add(List.of(String.valueOf(index++), String.valueOf(item.get("productName")),
                text((String) item.get("model"), 128, "型号"), String.valueOf(item.get("specification")), String.valueOf(item.get("baseUnit")),
                String.valueOf(item.get("quantity")), String.valueOf(item.get("unitPrice")),
                String.valueOf(item.get("amount")), String.valueOf(item.get("remark"))
                    + (decimal(item.get("roundingAdjustment")).signum() != 0 ? "（含累计舍入尾差）" : "")));
        var content = new LinkedHashMap<String, Object>();
        content.put("title", businessLabel(type) + label(type));
        content.put("companyName", detail.get("companyName")); content.put("counterpartyName", customer.get("name"));
        content.put("contact", customer.get("contact")); content.put("phone", customer.get("phone")); content.put("address", customer.get("address"));
        content.put("contractNo", detail.getOrDefault("originalDocumentNo", businessLabel(type) + "业务"));
        content.put("date", detail.get("orderDate")); content.put("totalAmount", detail.get("amount"));
        content.put("preparedByName", detail.get("preparedByName")); content.put("remark", detail.get("remark"));
        if ("SALES_ORDER".equals(type)) content.put("reviewedByName", detail.get("reviewedByName"));
        content.put("columns", List.of("序号", "品名", "型号", "规格", "单位", "数量", "单价", "金额", "备注"));
        content.put("rows", rows); content.put("blankRows", Math.max(8, rows.size()));
        if (detail.containsKey("taxPricing")) content.put("taxPricing", detail.get("taxPricing"));
        BusinessDocumentDO document = new BusinessDocumentDO();
        document.setId(id); document.setCompanyId(AuthContext.requireCompanyId());
        document.setDocumentNo(String.valueOf(detail.get("documentNo"))); document.setDocumentType(type);
        document.setSourceType(isPurchase(type) ? "QUICK_PURCHASE" : "RETAIL");
        document.setStatus(String.valueOf(detail.get("status"))); document.setContent(encode(content));
        return document;
    }

    private String verifiedName(Object userId) {
        return userId == null ? "" : Objects.toString(users.verifiedName(number(userId)), "");
    }

    private void processStock(long cid, Map<String, Object> document, Long warehouseId, Object taxDeductions) {
        access.requirePermission(cid, "inventory_receive");
        if (document.get("stock_processed_at") != null) return;
        if (warehouseId == null) throw new BusinessException("请选择仓库");
        var warehouses = jdbc.queryForList("SELECT id FROM warehouse WHERE id = ? AND company_id = ? AND enabled = 1 FOR UPDATE", warehouseId, cid);
        if (warehouses.isEmpty()) throw new BusinessException("仓库不存在或已停用");
        long documentId = number(document.get("id"));
        String type = String.valueOf(document.get("document_type"));
        boolean returning = isReturn(type);
        boolean purchasing = isPurchase(type);
        boolean inbound = purchasing != returning;
        Snapshot pricing = DocumentTaxPricing.read(storedJson(document.get("tax_pricing")));
        boolean pricedPurchase = pricing != null && purchasing && !returning;
        if (taxDeductions != null && !pricedPurchase) {
            throw new BusinessException("该单据无需填写采购进项税额");
        }
        Map<Integer, RetailTaxPricing.PurchaseCost> purchaseCosts = pricedPurchase
                ? RetailTaxPricing.purchaseCosts(json, pricing, taxDeductions) : Map.of();
        var lines = items(documentId);
        if (lines.stream().noneMatch(i -> "PRODUCT".equals(i.get("lineType")))) {
            throw new BusinessException("该单据没有需要处理库存的商品");
        }
        for (int index = 0; index < lines.size(); index++) {
            var item = lines.get(index);
            if (!"PRODUCT".equals(item.get("lineType"))) continue;
            String name = String.valueOf(item.get("productName")), spec = String.valueOf(item.get("specification")), unit = String.valueOf(item.get("baseUnit"));
            String model = text((String) item.get("model"), 128, "型号");
            var ids = jdbc.queryForList("SELECT id FROM inventory_product WHERE company_id = ? AND product_name = ? AND specification = ? AND base_unit = ? AND model = ?", Long.class, cid, name, spec, unit, model);
            long productId;
            if (ids.isEmpty()) {
                if (!inbound) throw new BusinessException(name + "没有库存，请先入库或选择暂不出库");
                jdbc.update("""
                        INSERT INTO inventory_product (id, company_id, product_name, model, specification, base_unit) VALUES (?, ?, ?, ?, ?, ?)
                        ON DUPLICATE KEY UPDATE id = id
                        """, ApplicationIds.next(), cid, name, model, spec, unit);
                productId = Objects.requireNonNull(jdbc.queryForObject("SELECT id FROM inventory_product WHERE company_id = ? AND product_name = ? AND specification = ? AND base_unit = ? AND model = ? FOR UPDATE", Long.class, cid, name, spec, unit, model));
            } else productId = ids.get(0);
            jdbc.update("""
                    INSERT INTO inventory_balance (id, company_id, warehouse_id, product_id, quantity, unit_price, inventory_amount)
                    VALUES (?, ?, ?, ?, 0, 0, 0) ON DUPLICATE KEY UPDATE id = id
                    """, ApplicationIds.next(), cid, warehouseId, productId);
            var balance = jdbc.queryForMap("SELECT quantity, unit_price, inventory_amount FROM inventory_balance WHERE company_id = ? AND warehouse_id = ? AND product_id = ? FOR UPDATE", cid, warehouseId, productId);
            BigDecimal quantity = decimal(item.get("quantity")), current = decimal(balance.get("quantity")), value = decimal(balance.get("inventory_amount"));
            BigDecimal cost = current.signum() == 0 ? decimal(balance.get("unit_price")) : value.divide(current, 6, RoundingMode.HALF_UP);
            RetailTaxPricing.PurchaseCost purchaseCost = purchaseCosts.get(index);
            if (pricedPurchase && purchaseCost == null) {
                throw new BusinessException("采购入库缺少对应商品价税明细");
            }
            if (returning) {
                var originalCost = jdbc.queryForList("SELECT inventory_unit_cost FROM retail_document_item WHERE id = ?",
                        number(item.get("originalItemId")));
                if (originalCost.isEmpty()) throw new BusinessException("原单商品不存在");
                if (originalCost.get(0).get("inventory_unit_cost") == null) {
                    throw new BusinessException(purchasing ? "请先完成原采购单入库，或选择暂不出库"
                            : "请先完成原销售单出库，或选择暂不入库");
                }
                if (inbound) cost = decimal(originalCost.get(0).get("inventory_unit_cost"));
            } else if (purchasing) {
                cost = purchaseCost == null ? decimal(item.get("unitPrice"))
                        : validDecimal(purchaseCost.costAmount().divide(quantity, 6, RoundingMode.HALF_UP),
                                6, false, "采购入库单位成本");
            }
            if (!inbound && current.compareTo(quantity) < 0)
                throw new BusinessException(name + "库存不足，请先处理库存");
            BigDecimal delta = inbound ? quantity : quantity.negate();
            BigDecimal next = current.add(delta);
            BigDecimal nextValue = current.signum() <= 0
                    ? cost.multiply(next).setScale(2, RoundingMode.HALF_UP)
                    : value.add(cost.multiply(delta).setScale(2, RoundingMode.HALF_UP));
            if (purchaseCost != null) {
                nextValue = current.signum() < 0
                        ? purchaseCost.costAmount().multiply(next).divide(quantity, 2, RoundingMode.HALF_UP)
                        : value.add(purchaseCost.costAmount());
            }
            if (next.signum() == 0) nextValue = BigDecimal.ZERO;
            BigDecimal nextPrice = next.signum() == 0 || (purchasing && inbound && current.signum() <= 0)
                    ? cost : nextValue.divide(next, 6, RoundingMode.HALF_UP);
            jdbc.update("UPDATE inventory_balance SET quantity = ?, unit_price = ?, inventory_amount = ?, updated_at = CURRENT_TIMESTAMP WHERE company_id = ? AND warehouse_id = ? AND product_id = ?", next, nextPrice, nextValue, cid, warehouseId, productId);
            jdbc.update("UPDATE retail_document_item SET inventory_unit_cost = ? WHERE id = ?", cost, item.get("id"));
            long transactionId = ApplicationIds.next();
            jdbc.update("""
                    INSERT INTO inventory_transaction (id, company_id, warehouse_id, product_id, biz_type, biz_id, quantity_delta, balance_after, created_by)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, transactionId, cid, warehouseId, productId, stockType(type), documentId, delta, next, AuthContext.userId());
            if (pricing != null) {
                jdbc.update("UPDATE inventory_transaction SET cost_amount_delta = ? WHERE id = ?",
                        nextValue.subtract(value), transactionId);
            }
        }
        if (pricedPurchase) {
            var costDetails = purchaseCosts.values().stream()
                    .sorted(Comparator.comparingInt(RetailTaxPricing.PurchaseCost::rowIndex))
                    .map(RetailTaxPricing.PurchaseCost::view).toList();
            jdbc.update("UPDATE retail_document SET purchase_tax_costs = ? WHERE id = ? AND company_id = ?",
                    encode(costDetails), documentId, cid);
        }
        jdbc.update("UPDATE retail_document SET warehouse_id = ?, stock_processed_at = CURRENT_TIMESTAMP WHERE id = ? AND company_id = ?", warehouseId, documentId, cid);
        String action = returning ? "退货" : purchasing ? "采购" : "销售";
        audit.log(cid, auditType(type), documentId, "STOCK", businessLabel(type) + action + (inbound ? "入库" : "出库"));
    }

    private NormalizedDocument normalizeItems(long cid, long customerId, String type, DocumentRequest request, Long selfId) {
        if (request.items() == null || request.items().isEmpty() || request.items().size() > 100)
            throw new BusinessException("请录入 1 至 100 条明细");
        boolean returning = isReturn(type);
        if (returning) required(request.remark(), 500, "退货原因");
        if (request.taxPricing() != null && !"PURCHASE_ORDER".equals(type)) {
            throw new BusinessException("仅零采采购单可录入报价和税务处理，退货继承原单");
        }
        RetailTaxPricing.Request pricingRequest = RetailTaxPricing.request(json, request.taxPricing(), request.items().size());
        Map<String, Object> original = returning
                ? requireOriginal(cid, customerId, type, request.originalDocumentId()) : Map.of();
        List<Map<String, Object>> originals = returning ? items(number(original.get("id"))) : List.of();
        Snapshot originalPricing = DocumentTaxPricing.read(storedJson(original.get("tax_pricing")));
        List<NormalizedItem> result = new ArrayList<>(); Set<Long> seen = new HashSet<>();
        List<Line> pricedLines = new ArrayList<>();
        for (int index = 0; index < request.items().size(); index++) {
            var item = request.items().get(index);
            if (item == null) throw new BusinessException("商品明细不能为空");
            BigDecimal quantity = validDecimal(item.quantity(), 4, true, "数量");
            String name, model, spec, unit, lineType; BigDecimal price; Long originalId = null;
            Map<String, Object> returnSource = null;
            if (returning) {
                originalId = item.originalItemId();
                if (originalId == null || !seen.add(originalId)) throw new BusinessException("请选择原单商品，且不要重复选择");
                final Long selected = originalId;
                var source = originals.stream().filter(i -> number(i.get("id")) == selected).findFirst()
                        .orElseThrow(() -> new BusinessException("退货商品不属于原" + originalLabel(type)));
                ensureReturnQuantity(source, quantity, selfId);
                returnSource = source;
                name = String.valueOf(source.get("productName")); spec = String.valueOf(source.get("specification"));
                model = text((String) source.get("model"), 128, "型号");
                unit = String.valueOf(source.get("baseUnit")); price = decimal(source.get("unitPrice")); lineType = String.valueOf(source.get("lineType"));
            } else {
                name = required(item.productName(), 128, "商品名称"); spec = text(item.specification(), 256, "规格");
                model = text(item.model(), 128, "型号");
                lineType = item.lineType() == null ? "PRODUCT" : item.lineType();
                if (!List.of("PRODUCT", "FEE").contains(lineType)) throw new BusinessException("明细类型不正确");
                unit = "FEE".equals(lineType) ? "项" : required(item.baseUnit(), 32, "单位");
                price = validDecimal(item.unitPrice(), 6, false, "单价");
                if ("FEE".equals(lineType) && quantity.compareTo(BigDecimal.ONE) != 0) throw new BusinessException("费用数量必须为 1");
            }
            BigDecimal amount;
            if (originalPricing != null) {
                Line source = pricingLine(originalPricing, originals.indexOf(returnSource));
                Amounts refund = pricedRefund(source, originalId, quantity, selfId);
                pricedLines.add(new Line(index, lineType, lineType + ":" + index, source.lineId(),
                        source.treatment(), source.taxRate(), quantity, price, refund));
                amount = refund.grossAmount();
            } else if (pricingRequest != null) {
                Line priced = pricingRequest.price(index, lineType, quantity, price);
                pricedLines.add(priced);
                amount = priced.amounts().grossAmount();
            } else {
                amount = returning ? refundAmount(returnSource, quantity, selfId)
                        : quantity.multiply(price).setScale(2, RoundingMode.HALF_UP);
            }
            checkAmount(amount);
            result.add(new NormalizedItem(originalId, lineType, name, model, spec, unit, quantity, price, amount, text(item.remark(), 500, "明细备注")));
        }
        checkAmount(total(result));
        Basis basis = originalPricing == null ? (pricingRequest == null ? null : pricingRequest.basis()) : originalPricing.basis();
        ObjectNode pricing = basis == null ? null : DocumentTaxPricing.write(json, basis, null,
                returning ? request.originalDocumentId() : null, pricedLines);
        return new NormalizedDocument(result, pricing);
    }

    private void validateCurrentRefund(long cid, Long id, Map<String, Object> row, String type) {
        var original = requireOriginal(cid, number(row.get("customer_id")), type, number(row.get("original_document_id")));
        var originals = items(number(original.get("id")));
        Snapshot originalPricing = DocumentTaxPricing.read(storedJson(original.get("tax_pricing")));
        Snapshot returnPricing = DocumentTaxPricing.read(storedJson(row.get("tax_pricing")));
        var returns = items(id);
        String message = "原" + originalLabel(type) + "已有新退货，请编辑刷新草稿金额后再确认";
        for (int index = 0; index < returns.size(); index++) {
            var item = returns.get(index);
            long originalId = number(item.get("originalItemId"));
            var source = originals.stream().filter(i -> number(i.get("id")) == originalId).findFirst()
                    .orElseThrow(() -> new BusinessException("原单商品不存在"));
            BigDecimal quantity = decimal(item.get("quantity"));
            ensureReturnQuantity(source, quantity, id);
            if (originalPricing == null) {
                if (refundAmount(source, quantity, id).compareTo(decimal(item.get("amount"))) != 0) {
                    throw new BusinessException(message);
                }
            } else {
                Line sourceLine = pricingLine(originalPricing, originals.indexOf(source));
                Amounts current = pricedRefund(sourceLine, originalId, quantity, id);
                if (returnPricing == null) throw new BusinessException(message);
                Amounts frozen = pricingLine(returnPricing, index).amounts();
                if (current.grossAmount().compareTo(frozen.grossAmount()) != 0
                        || current.taxAmount().compareTo(frozen.taxAmount()) != 0) {
                    throw new BusinessException(message);
                }
            }
        }
    }

    private Amounts pricedRefund(Line source, long originalItemId, BigDecimal quantity, Long selfId) {
        List<Map<String, Object>> earlier = jdbc.queryForList("""
                SELECT i.line_no, i.quantity, d.tax_pricing
                FROM retail_document_item i JOIN retail_document d ON d.id = i.document_id
                WHERE i.original_item_id = ? AND d.status = 'CONFIRMED'
                    AND d.document_type = 'PURCHASE_RETURN_ORDER' AND d.id <> ?
                """, originalItemId, selfId == null ? -1L : selfId);
        Amounts available = source.amounts();
        BigDecimal availableQuantity = source.quantity();
        for (Map<String, Object> line : earlier) {
            Snapshot prior = DocumentTaxPricing.read(storedJson(line.get("tax_pricing")));
            if (prior == null) throw new BusinessException("原采购单退货价税明细缺失");
            int index = Math.toIntExact(number(line.get("line_no"))) - 1;
            available = DocumentTaxPricing.minus(available, pricingLine(prior, index).amounts());
            availableQuantity = availableQuantity.subtract(decimal(line.get("quantity")));
        }
        if (quantity.compareTo(availableQuantity) > 0) throw new BusinessException("退货数量超过剩余可退数量");
        return RetailTaxPricing.refund(available, quantity, availableQuantity);
    }

    private void savePricing(long companyId, long documentId, ObjectNode pricing) {
        if (pricing != null) {
            jdbc.update("UPDATE retail_document SET tax_pricing = ? WHERE id = ? AND company_id = ?",
                    encode(pricing), documentId, companyId);
        }
    }

    private BigDecimal quoteAmount(Map<String, Object> item, Snapshot pricing, int index) {
        if (pricing == null) return decimal(item.get("amount"));
        Amounts amounts = pricingLine(pricing, index).amounts();
        return pricing.basis() == Basis.GROSS ? amounts.grossAmount() : amounts.netAmount();
    }

    private Line pricingLine(Snapshot pricing, int index) {
        if (index < 0 || index >= pricing.lines().size() || pricing.lines().get(index).rowIndex() != index) {
            throw new BusinessException("单据价税明细与商品行号不一致");
        }
        return pricing.lines().get(index);
    }

    private Map<String, Object> requireOriginal(long cid, long customerId, String returnType, Long id) {
        if (id == null) throw new BusinessException("请选择原" + originalLabel(returnType));
        var original = requireDocument(cid, id, true);
        boolean purchase = isPurchase(returnType);
        String originalType = orderType(purchase);
        if (number(original.get("customer_id")) != customerId || !originalType.equals(original.get("document_type"))
                || !"CONFIRMED".equals(original.get("status"))) {
            throw new BusinessException("请选择该" + (purchase ? "供应商" : "客户") + "已生效的" + originalLabel(returnType));
        }
        return original;
    }
    private void ensureReturnQuantity(Map<String, Object> original, BigDecimal quantity, Long selfId) {
        if (quantity.compareTo(decimal(original.get("quantity")).subtract(returnedQuantity(number(original.get("id")), selfId))) > 0)
            throw new BusinessException(String.valueOf(original.get("productName")) + "退货数量超过剩余可退数量");
    }
    private BigDecimal returnedQuantity(long originalItemId, Long selfId) {
        return jdbc.queryForObject("""
                SELECT COALESCE(SUM(i.quantity), 0) FROM retail_document_item i JOIN retail_document d ON d.id = i.document_id
                WHERE i.original_item_id = ? AND d.status = 'CONFIRMED'
                    AND d.document_type IN ('RETURN_ORDER', 'PURCHASE_RETURN_ORDER') AND d.id <> ?
                """, BigDecimal.class, originalItemId, selfId == null ? -1L : selfId);
    }
    private BigDecimal returnedAmount(long originalItemId, Long selfId) {
        return jdbc.queryForObject("""
                SELECT COALESCE(SUM(i.amount), 0) FROM retail_document_item i JOIN retail_document d ON d.id = i.document_id
                WHERE i.original_item_id = ? AND d.status = 'CONFIRMED'
                    AND d.document_type IN ('RETURN_ORDER', 'PURCHASE_RETURN_ORDER') AND d.id <> ?
                """, BigDecimal.class, originalItemId, selfId == null ? -1L : selfId);
    }
    private BigDecimal refundAmount(Map<String, Object> original, BigDecimal quantity, Long selfId) {
        long id = number(original.get("id"));
        return returnedQuantity(id, selfId).add(quantity).multiply(decimal(original.get("unitPrice")))
                .setScale(2, RoundingMode.HALF_UP).subtract(returnedAmount(id, selfId));
    }
    private void insertItems(long id, List<NormalizedItem> items) {
        int line = 1;
        for (var item : items) jdbc.update("""
                INSERT INTO retail_document_item (id, document_id, line_no, line_type, original_item_id, product_name,
                    model, specification, base_unit, quantity, unit_price, amount, remark) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, ApplicationIds.next(), id, line++, item.lineType(), item.originalId(), item.name(), item.model(), item.spec(), item.unit(), item.quantity(), item.price(), item.amount(), item.remark());
    }
    private List<Map<String, Object>> items(Long id) {
        var rows = jdbc.queryForList("""
                SELECT id, line_type AS lineType, original_item_id AS originalItemId, product_name AS productName,
                    model, specification, base_unit AS baseUnit, quantity, unit_price AS unitPrice, amount, remark
                FROM retail_document_item WHERE document_id = ? ORDER BY line_no
                """, id);
        for (var row : rows) {
            row.put("id", String.valueOf(row.get("id")));
            if (row.get("originalItemId") != null) row.put("originalItemId", String.valueOf(row.get("originalItemId")));
            for (String field : List.of("quantity", "unitPrice", "amount")) row.put(field, decimal(row.get(field)).toPlainString());
        }
        return rows;
    }
    private Map<String, Object> requireCustomer(long cid, Long id, boolean lock) {
        var rows = jdbc.queryForList("SELECT * FROM retail_customer WHERE company_id = ? AND id = ?" + (lock ? " FOR UPDATE" : ""), cid, id);
        if (rows.isEmpty()) throw new BusinessException("往来方不存在或无权访问"); return rows.get(0);
    }
    private Map<String, Object> requireDocument(long cid, Long id, boolean lock) {
        var rows = jdbc.queryForList("SELECT * FROM retail_document WHERE company_id = ? AND id = ?" + (lock ? " FOR UPDATE" : ""), cid, id);
        if (rows.isEmpty()) throw new BusinessException("单据不存在或无权访问"); return rows.get(0);
    }
    private Map<String, Object> customerView(Map<String, Object> row) {
        var view = new LinkedHashMap<String, Object>();
        view.put("id", String.valueOf(row.get("id"))); view.put("customerType", row.get("customer_type"));
        String direction = String.valueOf(row.getOrDefault("direction", "SALE"));
        boolean purchase = "PURCHASE".equals(direction);
        view.put("direction", direction);
        for (String field : List.of("name", "contact", "phone", "address", "remark")) view.put(field, row.get(field));
        view.put("invoiceTitle", row.get("invoice_title")); view.put("taxNo", row.get("tax_no"));
        BigDecimal amount = decimal(row.get("sales_amount")), returned = decimal(row.get("return_amount"));
        view.put(purchase ? "purchaseAmount" : "salesAmount", amount);
        view.put("returnAmount", returned);
        view.put(purchase ? "netPurchaseAmount" : "netSalesAmount", amount.subtract(returned));
        view.put(purchase ? "purchaseOrderCount" : "salesOrderCount", row.getOrDefault("sales_count", 0));
        return view;
    }

    private String customerDirection(String direction) {
        if ("SALE".equals(direction) || "PURCHASE".equals(direction)) return direction;
        throw new BusinessException("业务方向不正确");
    }

    private String orderType(boolean purchase) {
        return purchase ? "PURCHASE_ORDER" : "SALES_ORDER";
    }

    private String returnType(boolean purchase) {
        return purchase ? "PURCHASE_RETURN_ORDER" : "RETURN_ORDER";
    }
    private Map<String, Object> documentView(Map<String, Object> row) {
        var view = new LinkedHashMap<String, Object>();
        view.put("id", String.valueOf(row.get("id"))); view.put("customerId", String.valueOf(row.get("customer_id")));
        view.put("documentNo", row.get("document_no")); view.put("documentType", row.get("document_type")); view.put("status", row.get("status"));
        view.put("direction", documentDirection(String.valueOf(row.get("document_type"))));
        view.put("orderDate", String.valueOf(row.get("order_date"))); view.put("amount", row.get("amount"));
        view.put("originalDocumentId", row.get("original_document_id") == null ? null : String.valueOf(row.get("original_document_id")));
        view.put("stockProcessed", row.get("stock_processed_at") != null); view.put("warehouseId", row.get("warehouse_id") == null ? null : String.valueOf(row.get("warehouse_id")));
        return view;
    }
    private long readCompany() {
        long cid = AuthContext.requireCompanyId(); access.requireAnyPermission(cid, "contract_view", "order_create", "reconciliation", "invoice_view"); return cid;
    }
    private long writeCompany() {
        long cid = AuthContext.requireCompanyId(); access.requirePermission(cid, "order_create"); return cid;
    }
    private String encode(Object value) {
        try { return json.writeValueAsString(value); } catch (Exception e) { throw new BusinessException("单据信息保存失败"); }
    }
    private Map<String, Object> decode(String value) {
        try { return json.readValue(value, new TypeReference<LinkedHashMap<String, Object>>() {}); }
        catch (Exception e) { throw new BusinessException("单据信息读取失败"); }
    }
    private JsonNode storedJson(Object value) {
        if (value == null) return null;
        try {
            return json.readTree(String.valueOf(value));
        } catch (Exception invalid) {
            throw new BusinessException("单据价税数据读取失败");
        }
    }
    private String text(String value, int limit, String label) {
        String result = value == null ? "" : value.trim(); if (result.length() > limit) throw new BusinessException(label + "过长"); return result;
    }
    private String required(String value, int limit, String label) {
        String result = text(value, limit, label); if (result.isEmpty()) throw new BusinessException("请填写" + label); return result;
    }
    private String documentType(String type) {
        if (!List.of("SALES_ORDER", "RETURN_ORDER", "PURCHASE_ORDER", "PURCHASE_RETURN_ORDER")
                .contains(type == null ? "" : type)) {
            throw new BusinessException("单据类型不正确");
        }
        return type;
    }
    private LocalDate date(String value) {
        try { return LocalDate.parse(value); } catch (Exception e) { throw new BusinessException("请填写正确的单据日期"); }
    }
    private BigDecimal validDecimal(BigDecimal value, int scale, boolean positive, String label) {
        if (value == null || value.scale() > scale || (positive ? value.signum() <= 0 : value.signum() < 0)
                || value.compareTo(BigDecimal.TEN.pow(18 - scale)) >= 0)
            throw new BusinessException(label + (positive ? "须大于零" : "不能为负") + "，最多 " + scale + " 位小数"); return value;
    }
    private void checkAmount(BigDecimal amount) {
        if (amount.signum() < 0) throw new BusinessException("金额不能为负数，请核对原单退货金额");
        if (amount.compareTo(new BigDecimal("9999999999999999.99")) > 0) throw new BusinessException("单据金额过大");
    }
    private static BigDecimal decimal(Object value) { return value == null ? BigDecimal.ZERO : new BigDecimal(String.valueOf(value)); }
    private static long number(Object value) { return Long.parseLong(String.valueOf(value)); }
    private static BigDecimal total(List<NormalizedItem> items) { return items.stream().map(NormalizedItem::amount).reduce(BigDecimal.ZERO, BigDecimal::add); }
    static String documentDirection(String type) { return isPurchase(type) ? "PURCHASE" : "SALE"; }
    private static boolean isPurchase(String type) {
        return "PURCHASE_ORDER".equals(type) || "PURCHASE_RETURN_ORDER".equals(type);
    }
    private static boolean isReturn(String type) {
        return "RETURN_ORDER".equals(type) || "PURCHASE_RETURN_ORDER".equals(type);
    }
    private static String businessLabel(String type) { return isPurchase(type) ? "零采" : "零售"; }
    private static String auditType(String type) { return isPurchase(type) ? "QUICK_PURCHASE_DOCUMENT" : "RETAIL_DOCUMENT"; }
    private static String originalLabel(String type) { return isPurchase(type) ? "采购单" : "销售单"; }
    private static String label(String type) { return isReturn(type) ? "退货单" : originalLabel(type); }
    private static String documentNumberPrefix(String type) {
        return switch (type) {
            case "PURCHASE_ORDER" -> "LCCG-";
            case "PURCHASE_RETURN_ORDER" -> "LCTH-";
            case "RETURN_ORDER" -> "LSTH-";
            default -> "LSXS-";
        };
    }
    private static String stockType(String type) {
        return switch (type) {
            case "PURCHASE_ORDER" -> "QUICK_PURCHASE";
            case "PURCHASE_RETURN_ORDER" -> "QUICK_PURCHASE_RETURN";
            case "RETURN_ORDER" -> "RETAIL_RETURN";
            default -> "RETAIL_SALE";
        };
    }
    private record NormalizedItem(Long originalId, String lineType, String name, String model, String spec, String unit,
                                  BigDecimal quantity, BigDecimal price, BigDecimal amount, String remark) {}
    private record NormalizedDocument(List<NormalizedItem> items, ObjectNode pricing) {}
}
