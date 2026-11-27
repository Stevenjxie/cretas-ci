package com.cretas.aims.service.importrecon;

import org.apache.poi.ss.usermodel.DateUtil;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.function.BiFunction;

final class ImportReconEngine {
    static final int MAX_DIFFERENCES = 100;
    static final int MAX_ROWS_PER_SHEET = 10_000;
    static final int MAX_ROWS_PER_RUN = 100_000;
    private static final BigDecimal MAX_QUANTITY = new BigDecimal("1000000000");

    enum Role { OUTPUT_BY_DAY, OUTPUT_BY_LOT }
    enum Unit { BOX, KG }
    enum Reason { NO_MATCHING_SOURCE, MISSING_SOURCE, INCOMPLETE_SOURCE, DUPLICATE_SOURCE, UNIT_UNAVAILABLE, INPUT_LIMIT,
        UNVERIFIED_UPLOAD }

    record Profile(Role role, String dateColumn, String codeColumn, String lotColumn, String quantityColumn, Unit unit) {}
    record Sheet(String name, String signature, int expectedRows, List<Long> readings, List<Long> observed) {}
    record Workbook(String hash, String name, List<Sheet> sheets) {}
    record Row(int index, String date, String code, String lot, String quantity) {}
    record Unchecked(LocalDate date, Role source, Reason reason) {}
    record Key(LocalDate date, String code) {}
    record Side(String file, List<String> sheets, List<String> lots, BigDecimal quantity) {}
    record Difference(LocalDate date, String code, Unit unit, Side day, Side lot, BigDecimal difference) {}
    record Result(int checkedDays, int found, List<Unchecked> unchecked, List<Difference> differences, Set<Key> matched) {
        static Result unchecked(Reason reason) {
            return new Result(0, 0, List.of(new Unchecked(null, null, reason)), List.of(), Set.of());
        }

        String status() {
            if (checkedDays == 0) return "NOT_MEASURED";
            return unchecked.isEmpty() ? "MEASURED" : "PARTIAL";
        }
    }

    private static final class Total {
        final Set<String> sheets = new TreeSet<>();
        final Set<String> lots = new TreeSet<>();
        BigDecimal quantity = BigDecimal.ZERO;
        Unit unit;
        boolean mixedUnits;

        void add(Sheet sheet, String lot, BigDecimal value, Unit rowUnit) {
            sheets.add(sheet.name());
            if (lot != null && lots.size() < 50) lots.add(lot);
            quantity = quantity.add(value);
            if (unit != null && unit != rowUnit) mixedUnits = true;
            unit = rowUnit;
        }

        Side side(String file, BigDecimal converted) {
            return new Side(file, List.copyOf(sheets), List.copyOf(lots), converted);
        }
    }

    private static final class SourceFile {
        final Workbook workbook;
        final Map<LocalDate, Map<String, Total>> days = new HashMap<>();
        final Set<LocalDate> incomplete = new HashSet<>();
        boolean unknownDate;

        SourceFile(Workbook workbook) {
            this.workbook = workbook;
        }

        void markIncomplete(LocalDate date) {
            if (date == null) unknownDate = true;
            else incomplete.add(date);
        }
    }

    static Result compare(List<Workbook> books, Map<String, Profile> profiles, Map<String, BigDecimal> kgPerBox,
                          ImportReconTolerance policy,
                          BiFunction<Sheet, Profile, List<Row>> load) {
        EnumMap<Role, List<SourceFile>> sources = new EnumMap<>(Role.class);
        for (Role role : Role.values()) sources.put(role, new ArrayList<>());
        Set<LocalDate> dates = new TreeSet<>();
        int rowBudget = MAX_ROWS_PER_RUN;
        for (Workbook book : books) {
            EnumMap<Role, SourceFile> fileSources = new EnumMap<>(Role.class);
            for (Sheet sheet : book.sheets()) {
                Profile profile = profiles.get(sheet.signature());
                if (profile != null) fileSources.computeIfAbsent(profile.role(), ignored -> new SourceFile(book));
            }
            for (Sheet sheet : book.sheets()) {
                Profile profile = profiles.get(sheet.signature());
                if (profile == null) {
                    // An unrecognised sibling can contain the missing part of any recognised source in this file.
                    fileSources.values().forEach(source -> source.markIncomplete(date(sheet.name())));
                    continue;
                }
                SourceFile source = fileSources.get(profile.role());
                List<Row> rows = List.of();
                if (!sheet.readings().isEmpty() && sheet.expectedRows() > 0
                        && sheet.expectedRows() <= MAX_ROWS_PER_SHEET) {
                    rowBudget -= sheet.expectedRows();
                    if (rowBudget < 0) return Result.unchecked(Reason.INPUT_LIMIT);
                    rows = load.apply(sheet, profile);
                }
                readSheet(sheet, profile, source, rows);
            }
            fileSources.forEach((role, file) -> {
                sources.get(role).add(file);
                dates.addAll(file.days.keySet());
                dates.addAll(file.incomplete);
            });
        }
        if (sources.values().stream().allMatch(List::isEmpty)) return Result.unchecked(Reason.NO_MATCHING_SOURCE);
        if (dates.isEmpty()) return Result.unchecked(Reason.INCOMPLETE_SOURCE);

        List<Difference> differences = new ArrayList<>();
        List<Unchecked> unchecked = new ArrayList<>();
        Set<Key> matched = new HashSet<>();
        int checked = 0;
        int found = 0;
        for (LocalDate date : dates) {
            SourceFile day = completeFile(sources.get(Role.OUTPUT_BY_DAY), date, Role.OUTPUT_BY_DAY, unchecked);
            SourceFile lot = completeFile(sources.get(Role.OUTPUT_BY_LOT), date, Role.OUTPUT_BY_LOT, unchecked);
            if (day == null || lot == null) continue;
            if (day.workbook.hash().equals(lot.workbook.hash())) {
                unchecked.add(new Unchecked(date, null, Reason.DUPLICATE_SOURCE));
                continue;
            }
            Map<String, Total> dayTotals = day.days.get(date);
            Map<String, Total> lotTotals = lot.days.get(date);
            Set<String> codes = new TreeSet<>(dayTotals.keySet());
            codes.addAll(lotTotals.keySet());
            Unit dayUnit = commonUnit(dayTotals);
            Unit lotUnit = commonUnit(lotTotals);
            boolean unitsComplete = true;
            Set<Key> equal = new HashSet<>();
            List<Difference> dayDifferences = new ArrayList<>();
            int foundToday = 0;
            for (String code : codes) {
                Total a = dayTotals.get(code);
                Total b = lotTotals.get(code);
                Unit leftUnit = a == null ? dayUnit : a.unit;
                Unit rightUnit = b == null ? lotUnit : b.unit;
                if (leftUnit == null || rightUnit == null) {
                    unitsComplete = false;
                    break;
                }
                Unit unit = leftUnit == rightUnit ? leftUnit : Unit.KG;
                BigDecimal left = quantity(a, unit, kgPerBox.get(code));
                BigDecimal right = quantity(b, unit, kgPerBox.get(code));
                if ((a != null && left == null) || (b != null && right == null)) {
                    unitsComplete = false;
                    break;
                }
                BigDecimal delta = (left == null ? BigDecimal.ZERO : left)
                        .subtract(right == null ? BigDecimal.ZERO : right);
                BigDecimal tolerance = unit == Unit.BOX ? BigDecimal.ZERO :
                        policy.limit(maxMagnitude(left, right));
                if (a != null && b != null && delta.abs().compareTo(tolerance) <= 0) {
                    equal.add(new Key(date, code));
                } else if (delta.abs().compareTo(tolerance) > 0) {
                    foundToday++;
                    if (differences.size() + dayDifferences.size() < MAX_DIFFERENCES) {
                        dayDifferences.add(new Difference(date, code, unit,
                                side(day, a, left), side(lot, b, right), delta));
                    }
                }
            }
            if (!unitsComplete) {
                unchecked.add(new Unchecked(date, null, Reason.UNIT_UNAVAILABLE));
                continue;
            }
            checked++;
            matched.addAll(equal);
            found += foundToday;
            differences.addAll(dayDifferences);
        }
        return new Result(checked, found, unchecked, differences, matched);
    }

    private static void readSheet(Sheet sheet, Profile profile, SourceFile source, List<Row> rows) {
        LocalDate sheetDate = date(sheet.name());
        LocalDate fixedDate = profile.dateColumn() == null ? sheetDate : null;
        if (rows.isEmpty() || rows.size() != sheet.expectedRows()
                || profile.dateColumn() == null && fixedDate == null) {
            source.markIncomplete(fixedDate);
            return;
        }
        for (int i = 0; i < rows.size(); i++) {
            if (rows.get(i).index() != i) {
                source.markIncomplete(fixedDate);
                return;
            }
        }
        LocalDate currentDate = fixedDate;
        for (Row row : rows) {
            if (profile.dateColumn() != null && text(row.date()) != null) currentDate = date(row.date());
            String code = text(row.code());
            String lot = text(row.lot());
            BigDecimal quantity = number(row.quantity());
            if (currentDate == null || code == null || code.length() > 100 || quantity == null
                    || profile.role() == Role.OUTPUT_BY_LOT && (lot == null || lot.length() > 200)) {
                source.markIncomplete(currentDate);
                continue;
            }
            source.days.computeIfAbsent(currentDate, ignored -> new HashMap<>())
                    .computeIfAbsent(code, ignored -> new Total()).add(sheet, lot, quantity, profile.unit());
        }
    }

    private static SourceFile completeFile(List<SourceFile> files, LocalDate date, Role role, List<Unchecked> unchecked) {
        List<SourceFile> dated = files.stream()
                .filter(file -> file.days.containsKey(date) || file.incomplete.contains(date)).toList();
        if (dated.size() > 1) {
            unchecked.add(new Unchecked(date, role, Reason.DUPLICATE_SOURCE));
        } else if (files.stream().anyMatch(file -> file.unknownDate || file.incomplete.contains(date))) {
            unchecked.add(new Unchecked(date, role, Reason.INCOMPLETE_SOURCE));
        } else if (dated.isEmpty()) {
            unchecked.add(new Unchecked(date, role, Reason.MISSING_SOURCE));
        } else {
            return dated.getFirst();
        }
        return null;
    }

    private static Unit commonUnit(Map<String, Total> totals) {
        Set<Unit> units = EnumSet.noneOf(Unit.class);
        for (Total total : totals.values()) {
            if (total.mixedUnits) return null;
            units.add(total.unit);
        }
        return units.size() == 1 ? units.iterator().next() : null;
    }

    private static BigDecimal quantity(Total total, Unit unit, BigDecimal conversion) {
        if (total == null || total.mixedUnits) return null;
        if (total.unit == unit) return total.quantity;
        return conversion == null ? null : total.quantity.multiply(conversion);
    }

    private static BigDecimal maxMagnitude(BigDecimal a, BigDecimal b) {
        return (a == null ? BigDecimal.ZERO : a.abs()).max(b == null ? BigDecimal.ZERO : b.abs());
    }

    private static Side side(SourceFile file, Total total, BigDecimal quantity) {
        return total == null ? new Side(file.workbook.name(), List.of(), List.of(), null)
                : total.side(file.workbook.name(), quantity);
    }

    private static String text(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    private static BigDecimal number(String raw) {
        String value = text(raw);
        if (value == null || !value.matches("[+]?[0-9]{1,10}(\\.[0-9]{1,6})?")) return null;
        BigDecimal number = new BigDecimal(value);
        return number.compareTo(MAX_QUANTITY) <= 0 ? number : null;
    }

    static LocalDate date(String raw) {
        String value = text(raw);
        if (value == null) return null;
        if (value.matches("[0-9]{5}(\\.0+)?")) {
            int serial = Integer.parseInt(value.substring(0, 5));
            return serial >= 36526 && serial <= 73050 ? DateUtil.getLocalDateTime(serial).toLocalDate() : null;
        }
        if (value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}[T ][0-9]{2}:[0-9]{2}.*")) {
            try {
                return java.time.LocalDateTime.parse(value.replace(' ', 'T')).toLocalDate();
            } catch (DateTimeParseException e) {
                return null;
            }
        }
        value = value.replace('年', '-').replace('月', '-').replace("日", "").replace('/', '-').replace('.', '-');
        if (!value.matches("[0-9]{4}-[0-9]{1,2}-[0-9]{1,2}")) return null;
        try {
            return LocalDate.parse(value, DateTimeFormatter.ofPattern("uuuu-M-d")
                    .withResolverStyle(java.time.format.ResolverStyle.STRICT));
        } catch (DateTimeParseException e) {
            return null;
        }
    }
}
