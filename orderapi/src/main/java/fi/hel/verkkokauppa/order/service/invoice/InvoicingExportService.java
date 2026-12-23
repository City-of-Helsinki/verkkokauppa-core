package fi.hel.verkkokauppa.order.service.invoice;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.dataformat.xml.XmlMapper;
import com.fasterxml.jackson.dataformat.xml.ser.ToXmlGenerator;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import fi.hel.verkkokauppa.common.configuration.ServiceUrls;
import fi.hel.verkkokauppa.common.error.CommonApiException;
import fi.hel.verkkokauppa.common.id.IncrementId;
import fi.hel.verkkokauppa.common.queue.service.SendNotificationService;
import fi.hel.verkkokauppa.common.rest.RestServiceClient;
import fi.hel.verkkokauppa.common.service.PriceConversionService;
import fi.hel.verkkokauppa.order.api.data.invoice.xml.LineItem;
import fi.hel.verkkokauppa.order.api.data.invoice.xml.Party;
import fi.hel.verkkokauppa.order.api.data.invoice.xml.SalesOrder;
import fi.hel.verkkokauppa.order.api.data.invoice.xml.SalesOrderContainer;
import fi.hel.verkkokauppa.order.model.Order;
import fi.hel.verkkokauppa.order.model.OrderItem;
import fi.hel.verkkokauppa.order.model.OrderItemMeta;
import fi.hel.verkkokauppa.order.model.invoice.OrderItemInvoicing;
import fi.hel.verkkokauppa.order.model.invoice.OrderItemInvoicingStatus;
import fi.hel.verkkokauppa.order.repository.jpa.OrderItemRepository;
import fi.hel.verkkokauppa.order.service.order.OrderItemMetaService;
import fi.hel.verkkokauppa.order.service.order.OrderService;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

import static java.util.stream.Collectors.groupingBy;

@Component
@Slf4j
public class InvoicingExportService {
    final IncrementId incrementId;

    final OrderItemRepository orderItemRepository;

    final RestServiceClient restServiceClient;
    final ServiceUrls serviceUrls;

    final OrderItemMetaService orderItemMetaService;

    final PriceConversionService priceConversionService;

    @Value("${invoice.notification.email}")
    String invoicedEmailRecipients;

    @Autowired
    private OrderService orderService;

    @Autowired
    private SendNotificationService sendNotificationService;

    @Autowired
    public InvoicingExportService(IncrementId incrementId, OrderItemRepository orderItemRepository, RestServiceClient restServiceClient, ServiceUrls serviceUrls, OrderItemMetaService orderItemMetaService, PriceConversionService priceConversionService) {
        this.incrementId = incrementId;
        this.orderItemRepository = orderItemRepository;
        this.restServiceClient = restServiceClient;
        this.serviceUrls = serviceUrls;
        this.orderItemMetaService = orderItemMetaService;
        this.priceConversionService = priceConversionService;
    }

    private Party orderItemInvoicingToParty(OrderItemInvoicing item, boolean isOrderParty) {
        Party party = new Party();

        party.setCustomerYid(truncate(item.getCustomerYid(), 9));
        party.setCustomerOvt(truncate(item.getCustomerOvt(), 17));
        // OrderParty should only have ovt and yid
        if (!isOrderParty) {
            party.setPriorityName1(truncate(item.getCustomerName(), 35));
            party.setPriorityAddress1(truncate(item.getCustomerAddress(), 35));
            party.setPriorityCity(truncate(item.getCustomerCity(), 35));
            party.setPriorityPostalcode(truncate(item.getCustomerPostcode(), 9));
        }

        return party;
    }

    private boolean partyAreEqual(Party p1, Party p2) {
        return p1.getCustomerYid().equals(p2.getCustomerYid()) && p1.getCustomerOvt().equals(p2.getCustomerOvt()) &&
                p1.getPriorityName1().equals(p2.getPriorityName1()) && p1.getPriorityAddress1().equals(p2.getPriorityAddress1()) &&
                p1.getPriorityCity().equals(p2.getPriorityCity()) && p1.getPriorityPostalcode().equals(p2.getPriorityPostalcode());
    }

    private boolean productInvoicingAreEqual(SalesOrder salesOrder, OrderItemInvoicing item) {
        return salesOrder.getOrderType().equals(item.getOrderType()) && salesOrder.getSalesOrg().equals(item.getSalesOrg()) &&
                salesOrder.getSalesOffice().equals(item.getSalesOffice()) && salesOrder.getReferenceText().equals(item.getOrderIncrementId());
    }

    private String truncate(String str, int length) {
        if (str.length() <= length) {
            return str;
        } else {
            return str.substring(0, length);
        }
    }

    public SalesOrderContainer generateSalesOrderContainer(List<OrderItemInvoicing> orderItemInvoicings, List<OrderItemInvoicing> successfulInvoicings) throws IOException {
        log.info("order item invoicings to sales order container: {}", orderItemInvoicings);
        SalesOrderContainer salesOrderContainer = new SalesOrderContainer();
        List<SalesOrder> salesOrders = new ArrayList<>();
        Map<String, List<OrderItemInvoicing>> groupedInvoicings = orderItemInvoicings.stream()
                .collect(groupingBy(OrderItemInvoicing::getOrderIncrementId));
        for (Map.Entry<String, List<OrderItemInvoicing>> entry : groupedInvoicings.entrySet()) {

            List<OrderItemInvoicing> items = entry.getValue();
            LocalDate billingDate = null;
            SalesOrder salesOrder = new SalesOrder();
            salesOrder.setOrderType(items.get(0).getOrderType());
            salesOrder.setSalesOrg(items.get(0).getSalesOrg());
            salesOrder.setSalesOffice(items.get(0).getSalesOffice());

            // poNumber: "PONumber / LastName FirstName" or "LastName FirstName"
            Order order = orderService.findById(items.get(0).getOrderId());
            if (order == null) {
                log.error("failed to get order with id [" + items.get(0).getOrderId() + "] for creating invoice");
                sendNotificationService.sendErrorNotification("Failed to get order with id [" + items.get(0).getOrderId() + "] from database required for creating an invoice. ",
                        "Order is null. There might have been a hiccup in the network/elasticsearch connection.",
                        "Warning - Failed to get order from database for creating invoice");
                continue;
            }
            String customerFirstName = order.getCustomerFirstName();
            String customerLastName = order.getCustomerLastName();
            StringBuilder builder = new StringBuilder();
            if (items.get(0).getPoNumber() != null && !items.get(0).getPoNumber().isEmpty()) {
                builder.append(items.get(0).getPoNumber());
                builder.append(" / ");
            }
            builder.append(customerLastName);
            builder.append(" ");
            builder.append(customerFirstName);
            salesOrder.setPoNumber(builder.toString());

            salesOrder.setBillTextL1("Laskun sisältöä koskevissa kysymyksissä voit olla yhteydessä ");
            salesOrder.setBillTextL2(items.get(0).getInvoicingContactInfo());
            salesOrder.setReferenceText(items.get(0).getOrderIncrementId());

            Party customer = orderItemInvoicingToParty(items.get(0), false);

            salesOrder.setBillingParty1(customer);
            salesOrder.setPayerParty(customer);
            salesOrder.setOrderParty(orderItemInvoicingToParty(items.get(0), true));

            List<LineItem> lineItems = new ArrayList<>();
            for (OrderItemInvoicing item : items) {
                if( billingDate == null || billingDate.isBefore(item.getInvoicingDate()) ){
                    billingDate = item.getInvoicingDate();
                }
                LineItem lineItem = new LineItem();
                lineItem.setOrderItemId(item.getOrderItemId());
                lineItem.setMaterial(item.getMaterial());
                lineItem.setMaterialDescription(item.getMaterialDescription());
                lineItem.setQuantity(Integer.toString(item.getQuantity()));
                lineItem.setNetPrice(item.getPriceNet());
                lineItem.setOrderItemNumber(item.getInternalOrder());
                lineItem.setProfitCenter(item.getProfitCenter());
                lineItem.setWbsElement(item.getProject());
                lineItem.setFunctionalArea(item.getOperationArea());

                // update LineItem with metadata
                lineItem = updateLineItemWithMetaData(lineItem);

                lineItems.add(lineItem);

                if (!productInvoicingAreEqual(salesOrder, item) || !partyAreEqual(customer, orderItemInvoicingToParty(item, false))) {
                    log.error("mismatching order item invoicings for an order: {}", items);
                    throw new Error("Mismatching line items for sales order");
                }
            }
            salesOrder.setLineItems(lineItems);

            salesOrder.setReference(Long.toString(incrementId.generateInvoicingIncrementId()));
            salesOrder.setBillingDate(billingDate != null ? billingDate : LocalDate.now());
            salesOrders.add(salesOrder);
            successfulInvoicings.add(items.get(0));
        }
        salesOrderContainer.setSalesOrders(salesOrders);
        return salesOrderContainer;
    }

    public void copyExportedDataToOrderItems(SalesOrderContainer salesOrderContainer) {
        for (SalesOrder salesOrder : salesOrderContainer.getSalesOrders()) {
            for (LineItem lineItem : salesOrder.getLineItems()) {
                OrderItem orderItem = orderItemRepository.findById(lineItem.getOrderItemId()).orElseThrow();
                orderItem.setInvoicingStatus(OrderItemInvoicingStatus.INVOICED);
                orderItem.setInvoicingIncrementId(salesOrder.getReference());
                orderItemRepository.save(orderItem);
            }
        }
    }

    public String getSalesOrderContainerFilename(SalesOrderContainer salesOrderContainer) {
        // assume senderId is constant and billingDate is today
        SalesOrder salesOrder = salesOrderContainer.getSalesOrders().get(0);
        String date = salesOrder.getBillingDate().format(DateTimeFormatter.ofPattern("yyyyMMdd"));
        return "MTIL_IN_" + salesOrder.getSenderId() + "_" + date + ".xml";
    }

    public String salesOrderContainerToXml(SalesOrderContainer container) throws JsonProcessingException {
        XmlMapper mapper = new XmlMapper();
        mapper.setSerializationInclusion(JsonInclude.Include.NON_EMPTY);
        mapper.configure(ToXmlGenerator.Feature.WRITE_XML_DECLARATION, true);
        mapper.registerModule(new JavaTimeModule());
        return mapper.writeValueAsString(container);
    }

    public JSONObject generateInvoicedEmail(SalesOrderContainer salesOrderContainer) {
        JSONObject json = new JSONObject();
        json.put("id", UUID.randomUUID().toString());
        json.put("receiver", invoicedEmailRecipients);
        json.put("header", "Invoicing xml sent to SAP");

        String salesOrgTotalsString = getSalesOrgTotals(salesOrderContainer);

        String body = String.format("<!DOCTYPE html><html><body><p>Sent invoicing xml with id 395 to SAP on %s with %d invoicings<br/>%s</p></body></html>",
                LocalDateTime.now().format(DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss")),
                salesOrderContainer.getSalesOrders().size(),
                salesOrgTotalsString);
        json.put("body", body);
        return json;
    }

    public void sendInvoicedEmail(JSONObject json) {
        restServiceClient.makePostCall(serviceUrls.getMessageServiceUrl() + "/message/send/email", json.toString());
    }

    private LineItem updateLineItemWithMetaData(LineItem lineItem) {
        // get visible metadata for orderitem
        List<OrderItemMeta> visibleOrderItemMetas = orderItemMetaService.findVisibleMetaByOrderItemId(lineItem.getOrderItemId());
        visibleOrderItemMetas.sort(Comparator.comparing(OrderItemMeta::getOrdinal));
        // loop through orderItemMetas
        int textIndex = 1;
        // LineTextL1 to LineTextL6, meta index 0...5
        for ( int i = 0; i < 6 && i < visibleOrderItemMetas.size(); i++ ) {
            OrderItemMeta meta = visibleOrderItemMetas.get(i);
            String text = meta.getLabel() + " " + meta.getValue();
            // meta index 0 goes to LineTextL1 etc.
            setLineText(lineItem, i+1, meta);
        }
        for (OrderItemMeta meta : visibleOrderItemMetas){

        }
        return lineItem;

    }

    private void setLineText(LineItem lineItem, int textIndex, OrderItemMeta meta) {
        // Build text
        String text = meta.getLabel() + " " + meta.getValue();

        // Truncate if longer than 70 chars
        if (text.length() > 70) {
            text = text.substring(0, 67) + "...";
        }

        try {
            // Dynamically call the correct setter (setLineTextL1, L2, etc.)
            Method method = lineItem.getClass()
                    .getMethod("setLineTextL" + textIndex, String.class);
            method.invoke(lineItem, text);
        } catch (NoSuchMethodException | IllegalAccessException | InvocationTargetException e) {
            log.error("Failed to add line item texts for invoice, orderItemId: {}", lineItem.getOrderItemId(), e);
            // Optional: log warning or handle gracefully
            throw new CommonApiException(
                    HttpStatus.INTERNAL_SERVER_ERROR,
                    new fi.hel.verkkokauppa.common.error.Error("failed-to-add-line-item-texts-for-invoice", "failed to add line item texts for invoice")
            );
        }
    }

    //
    // goes through all orders and collects invoice totals by sales organization
    // returns results as string delimited by <br>
    //
    private String getSalesOrgTotals(SalesOrderContainer salesOrderContainer){
        // calculate totals by salesorg
        Map<String, Integer> salesOrgTotals = new HashMap<>();
        Map<String, Integer> salesOrgInvoiceCount = new HashMap<>();
        // loop all orders
        for ( int i=0; i<salesOrderContainer.getSalesOrders().size(); i++ ) {
            SalesOrder salesOrder = salesOrderContainer.getSalesOrders().get(i);
            String salesOrg = salesOrder.getSalesOrg();
            // get current total for this salesOrg
            Integer currentTotals = salesOrgTotals.get(salesOrg);
            if (currentTotals == null) {
                // if total for this org did not exist yet then set it as 0
                currentTotals = 0;
            }
            Integer currentCount = salesOrgInvoiceCount.get(salesOrg);
            if (currentCount == null) {
                // if total for this org did not exist yet then set it as 0
                currentCount = 0;
            }
            List<LineItem> lineItems = salesOrder.getLineItems();
            // loop all order items
            for(int j=0; j<lineItems.size(); j++) {
                // split euro string to euros and cents
                currentTotals += priceConversionService.convertEuroStringToIntegerCents(lineItems.get(j).getNetPrice());
                currentCount++;
            }
            // set new totals for this org
            salesOrgTotals.put(salesOrg, currentTotals);
            salesOrgInvoiceCount.put(salesOrg, currentCount);
        }

        StringBuilder salesOrgTotalsString = new StringBuilder();
        // create sales org totals string from all sales organisations included
        for (Map.Entry<String, Integer> entry : salesOrgTotals.entrySet()) {
            String salesOrg = entry.getKey();
            // make total amount string from big integer sum
            String totalStr = priceConversionService.convertIntegerCentsToEuroString(entry.getValue());
            Integer currentCount = salesOrgInvoiceCount.get(salesOrg);

            salesOrgTotalsString.append(String.format("Sales Organization: %s; Invoices:%s; Total Net: %s<br/>",
                    salesOrg, Integer.toString(currentCount), totalStr));
        }
        return salesOrgTotalsString.toString();
    }
}
