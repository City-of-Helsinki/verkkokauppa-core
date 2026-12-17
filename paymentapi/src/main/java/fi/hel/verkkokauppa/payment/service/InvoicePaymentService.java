package fi.hel.verkkokauppa.payment.service;

import fi.hel.verkkokauppa.common.constants.OrderType;
import fi.hel.verkkokauppa.common.elastic.search.SearchService;
import fi.hel.verkkokauppa.common.error.CommonApiException;
import fi.hel.verkkokauppa.common.error.Error;
import fi.hel.verkkokauppa.common.rest.CommonServiceConfigurationClient;
import fi.hel.verkkokauppa.payment.api.data.GetPaymentRequestDataDto;
import fi.hel.verkkokauppa.payment.api.data.OrderDto;
import fi.hel.verkkokauppa.payment.api.data.OrderItemDto;
import fi.hel.verkkokauppa.payment.api.data.PaymentReturnDto;
import fi.hel.verkkokauppa.payment.constant.PaymentGatewayEnum;
import fi.hel.verkkokauppa.payment.model.Payer;
import fi.hel.verkkokauppa.payment.model.Payment;
import fi.hel.verkkokauppa.payment.model.PaymentItem;
import fi.hel.verkkokauppa.payment.model.PaymentStatus;
import fi.hel.verkkokauppa.payment.repository.PayerRepository;
import fi.hel.verkkokauppa.payment.repository.PaymentItemRepository;
import fi.hel.verkkokauppa.payment.repository.PaymentRepository;
import fi.hel.verkkokauppa.payment.util.PaymentUtil;
import lombok.extern.slf4j.Slf4j;
import org.elasticsearch.index.query.BoolQueryBuilder;
import org.elasticsearch.index.query.QueryBuilders;
import org.elasticsearch.search.builder.SearchSourceBuilder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.text.SimpleDateFormat;
import java.util.List;
import java.util.Objects;

@Service
@Slf4j
public class InvoicePaymentService {
    private final PaymentRepository paymentRepository;
    private final PayerRepository payerRepository;
    private final PaymentItemRepository paymentItemRepository;
    private Environment env;
    private final CommonServiceConfigurationClient commonServiceConfigurationClient;
    private final OnlinePaymentService onlinePaymentService;
    private final SearchService searchService;

    @Autowired
    InvoicePaymentService(PaymentRepository paymentRepository,
                          PayerRepository payerRepository,
                          PaymentItemRepository paymentItemRepository,
                          Environment env,
                          CommonServiceConfigurationClient commonServiceConfigurationClient,
                          OnlinePaymentService onlinePaymentService,
                          SearchService searchService) {
        this.paymentRepository = paymentRepository;
        this.payerRepository = payerRepository;
        this.paymentItemRepository = paymentItemRepository;
        this.env = env;
        this.commonServiceConfigurationClient = commonServiceConfigurationClient;
        this.onlinePaymentService = onlinePaymentService;
        this.searchService = searchService;
    }

    public Payment createFromOrder(GetPaymentRequestDataDto dto) {
        OrderDto order = dto.getOrder().getOrder();
        List<OrderItemDto> items = dto.getOrder().getItems();

        if (items.isEmpty()) {
            throw new IllegalArgumentException("Items cannot be empty.");
        }

        String namespace = order.getNamespace();
        String orderId = order.getOrderId();
        String orderStatus = order.getStatus();
        String userId = order.getUser();

        isValidOrderStatusToCreatePayment(orderId, orderStatus);
        isValidUserToCreatePayment(orderId, userId);

        boolean isRecurringOrder = order.getType().equals(OrderType.SUBSCRIPTION);
        String paymentType = isRecurringOrder ? OrderType.SUBSCRIPTION : OrderType.ORDER;

        String paymentId = PaymentUtil.generatePaymentOrderNumber(order.getOrderId());

        String paytrailMerchantId = commonServiceConfigurationClient.getMerchantConfigurationValue(dto.getMerchantId(), namespace, "merchantPaytrailMerchantId");
        log.debug("In createFromOrder, found paytrailMerchantId: {}", paytrailMerchantId);

        Timestamp timestamp = new Timestamp(System.currentTimeMillis());
        SimpleDateFormat sdf = new SimpleDateFormat("yyyyMMdd-HHmmss");

        Payment payment = new Payment();
        payment.setPaymentId(paymentId);
        payment.setNamespace(order.getNamespace());
        payment.setOrderId(order.getOrderId());
        payment.setUserId(order.getUser());
        payment.setPaymentMethod(dto.getPaymentMethod());
        payment.setPaymentMethodLabel(dto.getPaymentMethodLabel());
        payment.setTimestamp(sdf.format(timestamp));
        payment.setAdditionalInfo("{\"payment_method\": " + dto.getPaymentMethod() + "}");
        payment.setPaymentType(paymentType);
        payment.setStatus(PaymentStatus.CREATED);
        payment.setTotalExclTax(new BigDecimal(order.getPriceNet()));
        payment.setTaxAmount(new BigDecimal(order.getPriceVat()));
        payment.setTotal(new BigDecimal(order.getPriceTotal()));
        payment.setPaymentGateway(PaymentGatewayEnum.INVOICE);
        payment.setMerchantId(dto.getMerchantId());
        payment.setPaytrailMerchantId(paytrailMerchantId);

        createPayer(order, paymentId);

        for (OrderItemDto item : items) {
            createPaymentItem(item, paymentId, order.getOrderId());
        }

        log.debug("creating payment for namespace: " + namespace + " with paymentId: " + paymentId);
        paymentRepository.save(payment);

        return payment;
    }

    private void isValidOrderStatusToCreatePayment(String orderId, String orderStatus) {
        // check order status, can only create payment for confirmed orders
        if (!"confirmed".equals(orderStatus)) {
            log.warn("creating payment for unconfirmed order rejected, orderId: " + orderId);
            throw new CommonApiException(
                    HttpStatus.FORBIDDEN,
                    new Error("rejected-creating-payment-for-unconfirmed-order", "rejected creating payment for unconfirmed order, order id [" + orderId + "]")
            );
        }
    }

    private void isValidUserToCreatePayment(String orderId, String userId) {
        if (userId == null || userId.isEmpty()) {
            log.warn("creating payment without user rejected, orderId: " + orderId);
            throw new CommonApiException(
                    HttpStatus.FORBIDDEN,
                    new Error("rejected-creating-payment-for-order-without-user", "rejected creating payment for order without user, order id [" + orderId + "]")
            );
        }
    }

    private void createPaymentItem(OrderItemDto itemDto, String paymentId, String orderId) {
        PaymentItem item = new PaymentItem();
        item.setPaymentId(paymentId);
        item.setOrderId(orderId);
        item.setProductId(itemDto.getProductId());
        item.setProductName(itemDto.getProductName());
        item.setQuantity(item.getQuantity());
        item.setRowPriceNet(itemDto.getRowPriceNet());
        item.setRowPriceVat(itemDto.getRowPriceVat());
        item.setRowPriceTotal(itemDto.getRowPriceTotal());
        item.setTaxPercent(itemDto.getVatPercentage());
        item.setPriceNet(itemDto.getPriceNet());
        item.setTaxAmount(itemDto.getPriceVat());
        item.setPriceGross(itemDto.getPriceGross());

        paymentItemRepository.save(item);
    }

    private void createPayer(OrderDto orderDto, String paymentId) {
        Payer payer = new Payer();
        payer.setPaymentId(paymentId);
        payer.setFirstName(orderDto.getCustomerFirstName());
        payer.setLastName(orderDto.getCustomerLastName());
        payer.setEmail(orderDto.getCustomerEmail());

        payerRepository.save(payer);
    }

    public String getPaymentUrl(String orderId, String userId) {
        return env.getRequiredProperty("invoice_payment_url") + "?orderId=" + orderId + "&user=" + userId;
    }

    public boolean validatePayment(Payment payment) {
        boolean isValid = false;
        if( payment != null ){
            BigDecimal zeroValue = BigDecimal.ZERO;
            boolean paymentValidation = payment.getTotal().compareTo(zeroValue) > 0;
            boolean gatewayValidation = payment.getPaymentGateway().equals(PaymentGatewayEnum.INVOICE);
            // check that total is zero and gateway is free
            isValid = gatewayValidation && paymentValidation;
        }
        return isValid;
    }

    public PaymentReturnDto createPaymentReturnDto(boolean isValid) {
        boolean isPaymentPaid = true;
        boolean canRetry = false;
        boolean isAuthorized = false;

        return new PaymentReturnDto(isValid, isPaymentPaid, canRetry, isAuthorized);
    }

    public Payment findInvoicePaymentByIdValidateByUser(String namespace, String orderId, String userId) throws IOException {
        Payment payment = this.onlinePaymentService.getPaymentForOrder(orderId);
        if (payment == null) {
            // KYV-1438 invoice subscription has no payment yet
            OrderDto order = this.getInvoiceOrder(orderId);

            if(Objects.equals(order.getType(), "subscription") && order.getInvoice() != null ){
                // this is invoice subscription, no payment is ok. Just return
                log.debug("This was new invoice subscription, no payment needed yet. OrderId: " + orderId);
                return null;
            }
            // not invoice subscription. Throw error for missing payment
            log.debug("no returnable payment, orderId: " + orderId);
            Error error = new Error("payment-not-found-from-backend", "paid or payable payment with order id [" + orderId + "] not found from backend");
            throw new CommonApiException(HttpStatus.NOT_FOUND, error);
        }

        String paymentUserId = payment.getUserId();
        if (!paymentUserId.equals(userId)) {
            log.error("unauthorized attempt to load payment, userId does not match");
            Error error = new Error("payment-not-found-from-backend", "payment with order id [" + orderId + "] and user id ["+ userId +"] not found from backend");
            throw new CommonApiException(HttpStatus.NOT_FOUND, error);
        }

        return payment;
    }

    // KYV-1438 get order to check if this is invoice subscription
    public OrderDto getInvoiceOrder(String orderId) throws IOException {
        SearchSourceBuilder ordersQueryBuilder = new SearchSourceBuilder();
        BoolQueryBuilder ordersQuery = QueryBuilders.boolQuery();

        ordersQueryBuilder.query(QueryBuilders.matchPhraseQuery("orderId", orderId));

        try {
            List<OrderDto> orders = searchService.searchAcrossIndexes(
                    List.of("orders"),
                    ordersQueryBuilder,
                    OrderDto.class
            );

            // one and only one order should be received
            if(orders == null || orders.size() != 1){
                log.debug("invoice order was not found with orderId: " + orderId);
                Error error = new Error("invoice-order-not-found", "invoice order with order id [" + orderId + "] not found from backend");
                throw new CommonApiException(HttpStatus.NOT_FOUND, error);
            }
            return orders.get(0);
        } catch(Exception e){

            log.error("Error while getting order orderId: " + orderId, e);

            throw e;
        }
    }
}
