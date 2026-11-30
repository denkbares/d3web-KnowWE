/*
 * Copyright (C) 2026 denkbares GmbH, Germany
 *
 * This is free software; you can redistribute it and/or modify it under the
 * terms of the GNU Lesser General Public License as published by the Free
 * Software Foundation; either version 3 of the License, or (at your option) any
 * later version.
 *
 * This software is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS
 * FOR A PARTICULAR PURPOSE. See the GNU Lesser General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with this software; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA, or see the FSF
 * site: http://www.fsf.org.
 */

package de.knowwe.ontology.sparql.benchmark;

import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellStyle;
import org.apache.poi.ss.usermodel.Font;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.jetbrains.annotations.NotNull;

/**
 * Writes the results of a SPARQL benchmark as Excel file: a sheet with the summary of each mode and a sheet with all
 * queries, the measurements of the modes side by side. Durations are numbers in milliseconds.
 *
 * @author Albrecht Striffler (denkbares GmbH)
 * @created 30.11.2026
 */
public class SparqlBenchmarkExcel {

	/**
	 * Excel limits the content of a cell to 32767 characters.
	 */
	private static final int MAX_CELL_LENGTH = 32767;

	private SparqlBenchmarkExcel() {
	}

	public static void write(@NotNull List<BenchmarkRun> runs, @NotNull String setup, @NotNull OutputStream out) throws IOException {
		try (XSSFWorkbook workbook = new XSSFWorkbook()) {
			CellStyle header = workbook.createCellStyle();
			Font bold = workbook.createFont();
			bold.setBold(true);
			header.setFont(bold);
			writeSummary(workbook.createSheet("Summary"), runs, setup, header);
			writeQueries(workbook.createSheet("Queries"), runs, header);
			workbook.write(out);
		}
	}

	private static void writeSummary(Sheet sheet, List<BenchmarkRun> runs, String setup, CellStyle header) {
		Row setupRow = sheet.createRow(0);
		setText(setupRow.createCell(0), "Setup").setCellStyle(header);
		setText(setupRow.createCell(1), setup);

		writeHeader(sheet.createRow(2), header, "Mode", "Queries", "Failed", "Time per pass [ms]", "Total time [ms]",
				"Measured passes [ms]");
		int rowIndex = 3;
		for (BenchmarkRun run : runs) {
			Row row = sheet.createRow(rowIndex++);
			setText(row.createCell(0), run.getMode().name());
			setNumber(row.createCell(1), run.getMeasurements().size());
			setNumber(row.createCell(2), run.getFailedCount());
			setNumber(row.createCell(3), run.getPassMillis());
			setNumber(row.createCell(4), run.getTotalMillis());
			setText(row.createCell(5), run.getPassDurations().stream().map(String::valueOf).collect(Collectors.joining(", ")));
		}
		Row note = sheet.createRow(rowIndex + 1);
		setText(note.createCell(0), "Time per pass: sum of the medians of the successful queries (sequential), "
									+ "median of the measured passes over all queries (parallel).");
		sheet.setColumnWidth(0, 20 * 256);
		for (int column = 1; column <= 5; column++) {
			sheet.setColumnWidth(column, 18 * 256);
		}
	}

	private static void writeQueries(Sheet sheet, List<BenchmarkRun> runs, CellStyle header) {
		List<String> headers = new ArrayList<>(List.of("Page", "Section ID", "Markups", "Rows"));
		for (BenchmarkRun run : runs) {
			String mode = capitalize(run.getMode().name());
			headers.addAll(List.of(mode + " median [ms]", mode + " min [ms]", mode + " max [ms]", mode + " runs [ms]"));
		}
		headers.addAll(List.of("Error", "Query"));
		writeHeader(sheet.createRow(0), header, headers.toArray(String[]::new));

		int count = runs.isEmpty() ? 0 : runs.get(0).getMeasurements().size();
		for (int i = 0; i < count; i++) {
			QueryMeasurement first = runs.get(0).getMeasurements().get(i);
			Row row = sheet.createRow(i + 1);
			int column = 0;
			setText(row.createCell(column++), first.getTitle());
			setText(row.createCell(column++), first.getSectionId());
			setNumber(row.createCell(column++), first.getOccurrences());
			int rows = -1;
			List<String> errors = new ArrayList<>();
			Cell rowsCell = row.createCell(column++);
			for (BenchmarkRun run : runs) {
				QueryMeasurement m = run.getMeasurements().get(i);
				rows = Math.max(rows, m.getRows());
				if (m.hasError()) errors.add(run.getMode() + ": " + m.getError());
				setNumber(row.createCell(column++), m.getMedian());
				setNumber(row.createCell(column++), m.getMin());
				setNumber(row.createCell(column++), m.getMax());
				setText(row.createCell(column++), m.getDurations().stream().map(String::valueOf).collect(Collectors.joining(", ")));
			}
			setNumber(rowsCell, rows);
			setText(row.createCell(column++), String.join("; ", errors));
			setText(row.createCell(column), first.getQuery().strip());
		}

		sheet.createFreezePane(0, 1);
		if (count > 0) sheet.setAutoFilter(new CellRangeAddress(0, count, 0, headers.size() - 1));
		sheet.setColumnWidth(0, 30 * 256);
		sheet.setColumnWidth(1, 34 * 256);
		for (int column = 2; column < headers.size() - 2; column++) {
			sheet.setColumnWidth(column, 14 * 256);
		}
		sheet.setColumnWidth(headers.size() - 2, 40 * 256);
		sheet.setColumnWidth(headers.size() - 1, 100 * 256);
	}

	private static void writeHeader(Row row, CellStyle style, String... titles) {
		for (int i = 0; i < titles.length; i++) {
			Cell cell = row.createCell(i);
			cell.setCellValue(titles[i]);
			cell.setCellStyle(style);
		}
	}

	/**
	 * Sets the number, or leaves the cell empty for negative values (not measured).
	 */
	private static void setNumber(Cell cell, long value) {
		if (value >= 0) cell.setCellValue(value);
	}

	private static Cell setText(Cell cell, String text) {
		if (text != null && !text.isEmpty()) {
			cell.setCellValue(text.length() > MAX_CELL_LENGTH ? text.substring(0, MAX_CELL_LENGTH) : text);
		}
		return cell;
	}

	private static String capitalize(String text) {
		return text.isEmpty() ? text : Character.toUpperCase(text.charAt(0)) + text.substring(1);
	}
}
