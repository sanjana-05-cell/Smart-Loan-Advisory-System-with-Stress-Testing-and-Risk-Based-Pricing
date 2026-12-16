# Smart Loan Advisory System with Stress Testing and Risk-Based Pricing

A console-based Java application with an SQLite database that checks loan
eligibility, explains the decision, prices the loan by risk and stress-tests
the borrower.

## Features
- Asset valuation with vehicle depreciation
- Risk score out of 100 and risk-based interest rate
- Explained decisions and counter offers
- Stress testing and fraud flags
- SQLite database, history, prepayment simulator and dashboard

## How to run
1. Install JDK 11 or newer.
2. Download sqlite-jdbc-3.46.1.3.jar from
   https://repo1.maven.org/maven2/org/xerial/sqlite-jdbc/3.46.1.3/sqlite-jdbc-3.46.1.3.jar
   and rename it to sqlite-jdbc.jar (keep it next to SmartLend.java).
3. Compile: javac -cp sqlite-jdbc.jar SmartLend.java
4. Run (Windows): java -cp ".;sqlite-jdbc.jar" SmartLend

## Team
[Sanjana N], [Ilakkhiya Tamilmalar]
