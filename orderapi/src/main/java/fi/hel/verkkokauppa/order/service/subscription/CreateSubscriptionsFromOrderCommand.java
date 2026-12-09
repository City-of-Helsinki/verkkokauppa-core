package fi.hel.verkkokauppa.order.service.subscription;

import fi.hel.verkkokauppa.order.api.data.OrderAggregateDto;
import fi.hel.verkkokauppa.order.api.data.OrderDto;
import fi.hel.verkkokauppa.order.api.data.OrderItemDto;

import fi.hel.verkkokauppa.order.api.data.subscription.SubscriptionDto;
import fi.hel.verkkokauppa.order.api.data.transformer.SubscriptionItemMetaTransformer;
import fi.hel.verkkokauppa.common.constants.OrderType;
import fi.hel.verkkokauppa.order.model.subscription.SubscriptionItemMeta;
import fi.hel.verkkokauppa.order.repository.jpa.SubscriptionItemMetaRepository;
import fi.hel.verkkokauppa.order.service.order.OrderService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

@Service
public class CreateSubscriptionsFromOrderCommand {

	private Logger log = LoggerFactory.getLogger(CreateSubscriptionsFromOrderCommand.class);

	@Autowired
	private SubscriptionItemMetaTransformer subscriptionItemMetaTransformer;

	@Autowired
	private SubscriptionItemMetaRepository subscriptionItemMetaRepository;

	@Autowired
	private OrderService orderService;

	private final CreateSubscriptionCommand createSubscriptionCommand;

	@Autowired
	public CreateSubscriptionsFromOrderCommand(
			CreateSubscriptionCommand createSubscriptionCommand
	) {
		this.createSubscriptionCommand = createSubscriptionCommand;
	}

	public Set<String> createFromOrder(OrderAggregateDto orderAggregateDto) {
		if (!canCreateFromOrder(orderAggregateDto)) {
			throw new IllegalArgumentException("Can't create subscription order from this order.");
		}
		log.info("SUBSCRIPTION create from order");

		Set<String> idList = new HashSet<>();

		for (OrderItemDto orderItemDto : orderAggregateDto.getItems()) {
			if (!canCreateFromOrderItem(orderItemDto)) {
				continue;
			}

			SubscriptionDto subscriptionDto = new SubscriptionDto();

			OrderDto orderDto = orderAggregateDto.getOrder();
			copyOrderFieldsToSubscription(orderDto, subscriptionDto);
			copyOrderItemFieldsToSubscription(orderItemDto, subscriptionDto);
			String id = createSubscriptionCommand.create(subscriptionDto);
			copyOrderItemMetaFieldsToSubscription(orderItemDto, id);

			orderService.linkToSubscription(orderDto.getOrderId(), orderDto.getUser(), id);
			idList.add(id);
		}

		return idList;
	}

	// KYV-1438 only one subscription created for invoice subscription
	public String createOneFromOrder(OrderAggregateDto orderAggregateDto) {
		if (!canCreateFromOrder(orderAggregateDto)) {
			throw new IllegalArgumentException("Can't create subscription order from this order.");
		}

		log.info("SUBSCRIPTION create ONE from order");

		SubscriptionDto subscriptionDto = new SubscriptionDto();

		OrderDto orderDto = orderAggregateDto.getOrder();
		copyOrderFieldsToSubscription(orderDto, subscriptionDto);
		copyOrderFieldsToInvoiceSubscription(orderDto, orderAggregateDto.getItems(), subscriptionDto);
		subscriptionDto.setInvoicingDate(orderDto.getInvoicingDate());
		String id = createSubscriptionCommand.create(subscriptionDto);

		if(orderAggregateDto.getItems() != null && orderAggregateDto.getItems().size() > 0) {
			OrderItemDto orderItemDto = orderAggregateDto.getItems().get(0);
			copyOrderItemMetaFieldsToSubscription(orderItemDto, id);
		}

		orderService.linkToSubscription(orderDto.getOrderId(), orderDto.getUser(), id);

		return id;
	}

	private void copyOrderFieldsToSubscription(OrderDto order, SubscriptionDto subscriptionDto) {
		// User fields
		subscriptionDto.setUser(order.getUser());
		subscriptionDto.setNamespace(order.getNamespace());
		// Customer fields
		subscriptionDto.setCustomerEmail(order.getCustomerEmail());
		subscriptionDto.setCustomerPhone(order.getCustomerPhone());
		subscriptionDto.setCustomerFirstName(order.getCustomerFirstName());
		subscriptionDto.setCustomerLastName(order.getCustomerLastName());

		// Adds relation to order
		subscriptionDto.setOrderId(order.getOrderId());
	}

	// KYV-1438 only one subscription created for invoice subscription
	private void copyOrderFieldsToInvoiceSubscription(OrderDto order, List<OrderItemDto> orderItems, SubscriptionDto subscriptionDto) {

		// Product data, if has items
		if(orderItems != null && orderItems.size() > 0) {
			OrderItemDto orderItem = orderItems.get(0);
			subscriptionDto.setProductId(orderItem.getProductId());
			subscriptionDto.setProductName(orderItem.getProductName());
			subscriptionDto.setProductLabel(orderItem.getProductLabel());
			subscriptionDto.setProductDescription(orderItem.getProductDescription());
			// needed for validation to pass
			subscriptionDto.setQuantity(orderItem.getQuantity());
			// used to creating subscription id
			subscriptionDto.setOrderItemId(orderItem.getOrderItemId());
			// Period data
			subscriptionDto.setPeriodFrequency(orderItem.getPeriodFrequency());
			subscriptionDto.setPeriodUnit(orderItem.getPeriodUnit());
			subscriptionDto.setPeriodCount(orderItem.getPeriodCount());
			// Relation data
			subscriptionDto.setMerchantId(orderItem.getMerchantId());
		} else {
			// in case we have no order items as in invoice subscriptions
			// needed for validation to pass
			subscriptionDto.setQuantity(1);
			// used to creating subscription id
			subscriptionDto.setOrderItemId(order.getOrderId());
		}

		// Date data
		subscriptionDto.setStartDate(order.getCreatedAt());

	}

	private void copyOrderItemFieldsToSubscription(OrderItemDto orderItem, SubscriptionDto subscriptionDto) {
		// Order item data
		subscriptionDto.setOrderItemId(orderItem.getOrderItemId());
		// Product data
		subscriptionDto.setProductId(orderItem.getProductId());
		subscriptionDto.setProductName(orderItem.getProductName());
		subscriptionDto.setProductLabel(orderItem.getProductLabel());
		subscriptionDto.setProductDescription(orderItem.getProductDescription());
		subscriptionDto.setQuantity(orderItem.getQuantity());
		subscriptionDto.setUnit(orderItem.getUnit());
		// Period data
		subscriptionDto.setPeriodFrequency(orderItem.getPeriodFrequency());
		subscriptionDto.setPeriodUnit(orderItem.getPeriodUnit());
		subscriptionDto.setPeriodCount(orderItem.getPeriodCount());
		// Price data
		subscriptionDto.setVatPercentage(orderItem.getVatPercentage());
		subscriptionDto.setPriceNet(orderItem.getPriceNet());
		subscriptionDto.setPriceVat(orderItem.getPriceVat());
		subscriptionDto.setPriceGross(orderItem.getPriceGross());
		// Date data
		subscriptionDto.setStartDate(orderItem.getStartDate());
		subscriptionDto.setBillingStartDate(orderItem.getBillingStartDate());
		// Relation data
		subscriptionDto.setMerchantId(orderItem.getMerchantId());
	}

	private void copyOrderItemMetaFieldsToSubscription(OrderItemDto orderItem, String subscriptionId) {
		if (!orderItem.getMeta().isEmpty()) {
			orderItem.getMeta().forEach(meta -> {
				SubscriptionItemMeta subscriptionItemMeta = subscriptionItemMetaTransformer.transformToEntity(meta);
				subscriptionItemMeta.setSubscriptionId(subscriptionId);
				SubscriptionItemMeta createdSubscriptionItemMeta = subscriptionItemMetaRepository.save(subscriptionItemMeta);
				log.debug("created new subscriptionItemMeta " + createdSubscriptionItemMeta.getOrderItemMetaId() + " from createdSubscriptionItemMeta: " + meta.getOrderItemMetaId());
			});
		}
	}

	private boolean canCreateFromOrder(OrderAggregateDto orderAggregateDto) {
		return orderAggregateDto.getOrder().getType().equals(OrderType.SUBSCRIPTION);
	}

	private boolean canCreateFromOrderItem(OrderItemDto item) {
		return item.getPeriodUnit() != null && item.getPeriodFrequency() != null;
	}
}
