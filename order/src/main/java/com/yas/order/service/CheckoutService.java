package com.yas.order.service;

import static com.yas.order.utils.Constants.ErrorCode.CHECKOUT_NOT_FOUND;

import com.yas.commonlibrary.constants.ApiConstant;
import com.yas.commonlibrary.constants.MessageCode;
import com.yas.commonlibrary.exception.ForbiddenException;
import com.yas.commonlibrary.exception.NotFoundException;
import com.yas.commonlibrary.utils.AuthenticationUtils;
import com.yas.order.mapper.CheckoutMapper;
import com.yas.order.model.Checkout;
import com.yas.order.model.CheckoutItem;
import com.yas.order.model.Order;
import com.yas.order.model.OrderAddress;
import com.yas.order.model.enumeration.CheckoutState;
import com.yas.order.repository.CheckoutRepository;
import com.yas.order.repository.OrderAddressRepository;
import com.yas.order.utils.Constants;
import com.yas.order.viewmodel.checkout.CheckoutItemPostVm;
import com.yas.order.viewmodel.checkout.CheckoutItemVm;
import com.yas.order.viewmodel.checkout.CheckoutPaymentMethodPutVm;
import com.yas.order.viewmodel.checkout.CheckoutPostVm;
import com.yas.order.viewmodel.checkout.CheckoutStatusPutVm;
import com.yas.order.viewmodel.checkout.CheckoutVm;
import com.yas.order.viewmodel.product.ProductCheckoutListVm;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.CollectionUtils;

@Slf4j
@Service
@Transactional
@RequiredArgsConstructor
public class CheckoutService {

    private static final int MONEY_SCALE = 2;
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    private final CheckoutRepository checkoutRepository;
    private final OrderService orderService;
    private final ProductService productService;
    private final CheckoutMapper checkoutMapper;
    private final OrderAddressRepository orderAddressRepository;
    private final TaxService taxService;

    /**
     * Creates a new {@link Checkout} object in a PENDING state.
     *
     * @param checkoutPostVm the view model containing checkout details and items
     * @return a {@link CheckoutVm} object representing the newly created checkout
     */
    public CheckoutVm createCheckout(CheckoutPostVm checkoutPostVm) {
        Checkout checkout = checkoutMapper.toModel(checkoutPostVm);
        checkout.setCheckoutState(CheckoutState.PENDING);
        checkout.setCustomerId(AuthenticationUtils.extractUserId());

        prepareCheckoutItems(checkout, checkoutPostVm);
        checkout = checkoutRepository.save(checkout);

        CheckoutVm checkoutVm = checkoutMapper.toVm(checkout);
        Set<CheckoutItemVm> checkoutItemVms = checkout.getCheckoutItems()
                .stream()
                .map(checkoutMapper::toVm)
                .collect(Collectors.toSet());
        log.info(Constants.MessageCode.CREATE_CHECKOUT, checkout.getId(), checkout.getCustomerId());
        return checkoutVm.toBuilder()
                .checkoutItemVms(checkoutItemVms)
                .build();
    }

    private void prepareCheckoutItems(Checkout checkout, CheckoutPostVm checkoutPostVm) {
        Set<Long> productIds = checkoutPostVm.checkoutItemPostVms()
                .stream()
                .map(CheckoutItemPostVm::productId)
                .collect(Collectors.toSet());

        List<CheckoutItem> checkoutItems = checkoutPostVm.checkoutItemPostVms()
                .stream()
                .map(checkoutMapper::toModel)
                .map(item -> attachCheckout(item, checkout))
                .toList();

        Map<Long, ProductCheckoutListVm> products = Optional
                .ofNullable(productService.getProductInfomation(productIds, 0, productIds.size()))
                .orElseGet(Map::of);

        requireProductsExist(products, productIds);
        Map<Long, BigDecimal> taxPercentByClassId
                = resolveTaxPercentByClassId(checkoutPostVm.shippingAddressId(), products.values());

        List<CheckoutItem> enrichedItems = enrichCheckoutItems(products, taxPercentByClassId, checkoutItems);

        checkout.setCheckoutItems(enrichedItems);
        checkout.setTotalAmount(calculateTotalAmount(enrichedItems));
        checkout.setTotalTax(calculateTotalTax(enrichedItems));
    }

    private CheckoutItem attachCheckout(CheckoutItem checkoutItem, Checkout checkout) {
        checkoutItem.setCheckout(checkout);
        return checkoutItem;
    }

    private void requireProductsExist(Map<Long, ProductCheckoutListVm> products, Set<Long> productIds) {
        productIds.stream()
                .filter(productId -> !products.containsKey(productId))
                .findFirst()
                .ifPresent(this::throwProductNotFound);
    }

    private void throwProductNotFound(Long productId) {
        throw new NotFoundException(MessageCode.PRODUCT_NOT_FOUND, productId);
    }

    private Map<Long, BigDecimal> resolveTaxPercentByClassId(
            String shippingAddressId, Collection<ProductCheckoutListVm> products) {
        return Optional.ofNullable(shippingAddressId)
                .map(Long::valueOf)
                .map(this::findAddress)
                .map(address -> loadTaxPercentByClassId(products, address))
                .orElseGet(Map::of);
    }

    private OrderAddress findAddress(Long addressId) {
        return orderAddressRepository.findById(addressId)
                .orElseThrow(() -> new NotFoundException(Constants.ErrorCode.ADDRESS_NOT_FOUND, addressId));
    }

    private Map<Long, BigDecimal> loadTaxPercentByClassId(
            Collection<ProductCheckoutListVm> products, OrderAddress address) {
        return products.stream()
                .map(ProductCheckoutListVm::getTaxClassId)
                .filter(Objects::nonNull)
                .distinct()
                .collect(Collectors.toMap(Function.identity(), taxClassId -> getTaxPercent(taxClassId, address)));
    }

    private BigDecimal getTaxPercent(Long taxClassId, OrderAddress address) {
        return Optional.ofNullable(taxService.getTaxPercentByAddress(
                        taxClassId, address.getCountryId(), address.getStateOrProvinceId(), address.getZipCode()))
                .map(BigDecimal::valueOf)
                .orElse(BigDecimal.ZERO);
    }

    private List<CheckoutItem> enrichCheckoutItems(
            Map<Long, ProductCheckoutListVm> products,
            Map<Long, BigDecimal> taxPercentByClassId,
            List<CheckoutItem> checkoutItems) {
        return checkoutItems.stream()
                .map(item -> enrichCheckoutItem(item, products.get(item.getProductId()), taxPercentByClassId))
                .toList();
    }

    private CheckoutItem enrichCheckoutItem(
            CheckoutItem item, ProductCheckoutListVm product, Map<Long, BigDecimal> taxPercentByClassId) {
        BigDecimal productPrice = BigDecimal.valueOf(product.getPrice());
        BigDecimal taxPercent = resolveTaxPercent(product.getTaxClassId(), taxPercentByClassId);
        return item.toBuilder()
                .productName(product.getName())
                .productPrice(productPrice)
                .taxAmount(calculateTaxAmount(productPrice, item.getQuantity(), taxPercent))
                .build();
    }

    private BigDecimal resolveTaxPercent(Long taxClassId, Map<Long, BigDecimal> taxPercentByClassId) {
        return Optional.ofNullable(taxClassId)
                .map(taxPercentByClassId::get)
                .orElse(BigDecimal.ZERO);
    }

    private BigDecimal calculateTaxAmount(BigDecimal unitPrice, int quantity, BigDecimal taxPercent) {
        return calculateLineAmount(unitPrice, quantity)
                .multiply(taxPercent)
                .divide(HUNDRED, MONEY_SCALE, RoundingMode.HALF_UP);
    }

    private BigDecimal calculateLineAmount(BigDecimal unitPrice, int quantity) {
        return unitPrice.multiply(BigDecimal.valueOf(quantity)).setScale(MONEY_SCALE, RoundingMode.HALF_UP);
    }

    private BigDecimal calculateTotalAmount(List<CheckoutItem> checkoutItems) {
        return checkoutItems.stream()
                .map(item -> calculateLineAmount(item.getProductPrice(), item.getQuantity()))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private BigDecimal calculateTotalTax(List<CheckoutItem> checkoutItems) {
        return checkoutItems.stream()
                .map(CheckoutItem::getTaxAmount)
                .filter(Objects::nonNull)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    public CheckoutVm getCheckoutPendingStateWithItemsById(String id) {
        Checkout checkout = checkoutRepository.findByIdAndCheckoutState(id, CheckoutState.PENDING).orElseThrow(()
                -> new NotFoundException(CHECKOUT_NOT_FOUND, id));

        if (isNotOwnedByCurrentUser(checkout)) {
            throw new ForbiddenException(ApiConstant.FORBIDDEN, "You can not view this checkout");
        }

        CheckoutVm checkoutVm = checkoutMapper.toVm(checkout);

        List<CheckoutItem> checkoutItems = checkout.getCheckoutItems();
        if (CollectionUtils.isEmpty(checkoutItems)) {
            return checkoutVm;
        }

        Set<CheckoutItemVm> checkoutItemVms = checkoutItems
                .stream()
                .map(checkoutMapper::toVm)
                .collect(Collectors.toSet());

        return checkoutVm.toBuilder().checkoutItemVms(checkoutItemVms).build();
    }

    public Long updateCheckoutStatus(CheckoutStatusPutVm checkoutStatusPutVm) {
        Checkout checkout = checkoutRepository.findById(checkoutStatusPutVm.checkoutId())
                .orElseThrow(() -> new NotFoundException(CHECKOUT_NOT_FOUND, checkoutStatusPutVm.checkoutId()));

        if (isNotOwnedByCurrentUser(checkout)) {
            throw new ForbiddenException(ApiConstant.FORBIDDEN, "You are not authorized to update this checkout");
        }

        checkout.setCheckoutState(CheckoutState.valueOf(checkoutStatusPutVm.checkoutStatus()));
        checkoutRepository.save(checkout);
        log.info(Constants.MessageCode.UPDATE_CHECKOUT_STATUS,
                checkout.getId(),
                checkoutStatusPutVm.checkoutStatus(),
                checkout.getCheckoutState()
        );
        Order order = orderService.findOrderByCheckoutId(checkoutStatusPutVm.checkoutId());
        return order.getId();
    }

    public void updateCheckoutPaymentMethod(String id, CheckoutPaymentMethodPutVm checkoutPaymentMethodPutVm) {
        Checkout checkout = checkoutRepository.findById(id)
                .orElseThrow(() -> new NotFoundException(CHECKOUT_NOT_FOUND, id));
        checkout.setPaymentMethodId(checkoutPaymentMethodPutVm.paymentMethodId());
        log.info(Constants.MessageCode.UPDATE_CHECKOUT_PAYMENT,
                checkout.getId(),
                checkoutPaymentMethodPutVm.paymentMethodId(),
                checkout.getPaymentMethodId()
        );
        checkoutRepository.save(checkout);
    }

    private boolean isNotOwnedByCurrentUser(Checkout checkout) {
        return !checkout.getCreatedBy().equals(AuthenticationUtils.extractUserId());
    }
}