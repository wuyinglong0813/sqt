package com.tradepass.module.trade.dal.mysql.order;

import com.tradepass.framework.common.exception.BusinessException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SalesPeriodBoundaryTest {
    @Test
    void resolvesCalendarWindowsAtNewYear() {
        LocalDate today = LocalDate.of(2027, 1, 1);
        assertEquals(new SalesPeriod(today, today.plusYears(1)), SalesPeriod.resolve("year", today));
        assertEquals(new SalesPeriod(today, today.plusMonths(1)), SalesPeriod.resolve("month", today));
        assertEquals(new SalesPeriod(today.minusMonths(11), today.plusMonths(1)), SalesPeriod.resolve("last12", today));
        assertEquals(new SalesPeriod(today.minusYears(1), today), SalesPeriod.resolve("2026", today));
        assertEquals(new SalesPeriod(today.minusMonths(1), today), SalesPeriod.resolve("2026-12", today));
        assertEquals(new SalesPeriod(today, today.plusMonths(1)), SalesPeriod.resolve("2027-01", today));
        assertEquals(29, SalesPeriod.resolve("2028-02", today).end().minusDays(1).getDayOfMonth());
    }

    @Test
    void includesBothEndpointMonthsAcrossYearsAndLeapDays() {
        assertEquals(new SalesPeriod(LocalDate.of(2026, 12, 1), LocalDate.of(2027, 2, 1)),
                SalesPeriod.resolve("2026-12~2027-01"));
        assertEquals(SalesPeriod.resolve("2028-02"), SalesPeriod.resolve("2028-02~2028-02"));
        assertEquals(SalesPeriod.resolve("2026"), SalesPeriod.resolve("2026-01~2026-12"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"2026-13", "2026-12~", "~2027-01", "2026~2027", "2026-1~2027-01",
            "2026-00~2027-01", "2026-12~2027-13", "2026-12~2027-01~2027-02", "2026-12/2027-01"})
    void rejectsMalformedDatesInsteadOfReturningCurrentYear(String value) {
        BusinessException error = assertThrows(BusinessException.class, () -> SalesPeriod.resolve(value));
        assertEquals(400, error.getCode());
    }

    @Test
    void rejectsReversedMonths() {
        BusinessException error = assertThrows(BusinessException.class, () -> SalesPeriod.resolve("2027-01~2026-12"));
        assertEquals(400, error.getCode());
        assertEquals("开始月份不能晚于结束月份", error.getMessage());
    }
}
