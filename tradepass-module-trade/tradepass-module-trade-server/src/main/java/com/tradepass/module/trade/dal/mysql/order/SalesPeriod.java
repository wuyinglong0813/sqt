package com.tradepass.module.trade.dal.mysql.order;

import com.tradepass.framework.common.exception.BusinessException;

import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.Locale;
import java.util.regex.Pattern;

/** Inclusive start and exclusive end for all home statistics. */
public record SalesPeriod(LocalDate start, LocalDate end) {
    private static final String YEAR = "[1-9][0-9]{3}";
    private static final String MONTH = YEAR + "-(?:0[1-9]|1[0-2])";
    private static final Pattern MONTHS = Pattern.compile("(" + MONTH + ")(?:~(" + MONTH + "))?");

    public static SalesPeriod resolve(String period) {
        return resolve(period, LocalDate.now(ZoneId.of("Asia/Shanghai")));
    }

    static SalesPeriod resolve(String period, LocalDate today) {
        String key = period == null ? "" : period.toLowerCase(Locale.ROOT);
        LocalDate month = today.withDayOfMonth(1);
        if ("last12".equals(key)) return new SalesPeriod(month.minusMonths(11), month.plusMonths(1));
        if ("month".equals(key)) return new SalesPeriod(month, month.plusMonths(1));
        var months = MONTHS.matcher(key);
        if (months.matches()) {
            YearMonth first = YearMonth.parse(months.group(1));
            YearMonth last = months.group(2) == null ? first : YearMonth.parse(months.group(2));
            if (first.isAfter(last)) throw new BusinessException("开始月份不能晚于结束月份");
            return new SalesPeriod(first.atDay(1), last.plusMonths(1).atDay(1));
        }
        // Keep the legacy fallback for named shortcuts, but never substitute this year for malformed dates.
        int year = today.getYear();
        if (key.matches(YEAR)) {
            year = Integer.parseInt(key);
        } else if (key.contains("~") || key.chars().anyMatch(Character::isDigit)) {
            throw new BusinessException("统计时间格式应为 YYYY、YYYY-MM 或 YYYY-MM~YYYY-MM");
        }
        LocalDate start = LocalDate.of(year, 1, 1);
        return new SalesPeriod(start, start.plusYears(1));
    }
}
