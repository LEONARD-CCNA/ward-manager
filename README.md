# ward-manager

Shows which hospital beds are free, whose turn it is for one, and what a stay costs. Kotlin with Ktor and SQLite, and web pages that need no JavaScript.

It grew out of a programming exercise at KCA University that worked out a hospital bill: a general ward costs KSh 2,000 a day, a private one KSh 5,000, and there is 10% off for more than 10 days. The billing here follows the same rules. The rest is my own design for the part that comes before a bill: beds, admissions, moves, the waiting list and discharges. The patients in the demo are made up.

## Try it

You need Java 21 or later.

```bash
./gradlew run --args=demo
```

Open http://localhost:8080 and sign in as `Wanjiku` with `demo-password`. `Kevin` has the same password and only does billing. The demo keeps everything in memory.

For real use, add someone and start it. Data goes into `data/wards.sqlite3`.

```bash
./gradlew installDist
PASSWORD=... build/install/ward-manager/bin/ward-manager add-staff Wanjiku both
build/install/ward-manager/bin/ward-manager serve
```

## What it does

- **The board** shows every bed: free, taken and by whom, waiting to be cleaned, or out of use.
- **The waiting list** puts urgent patients first, then whoever has waited longest. When a bed comes free, it names the first person on the list who can have it.
- **Admissions** only go to a bed that is clean, in use, and in a ward for that patient. A ward can be for women, men, children under 13, or anyone.
- **Discharging or moving** someone sends their bed for cleaning, and it can't be given away until someone says it is clean.
- **The bill** can be read at any time, and downloaded as a text file.
- **The log** says who did what, and when.

## How days are counted

The exercise only had a number of days. In a real ward somebody has to say what a day is, and when a patient changes wards at noon two answers are possible. This charges a day for each night, at the price of the ward that the patient slept in:

```text
BILL
Daniel Otieno, P-00003
17 Dec 2026 to today, not discharged yet

Men's ward, 4 days at KSh 2,000     KSh 8,000
Private wing, 2 days at KSh 5,000  KSh 10,000
---------------------------------------------
Total                              KSh 18,000
Paid                                    KSh 0
To pay                             KSh 18,000
```

- Someone who comes and goes on the same date pays for one day.
- Days in every ward count towards the discount. It starts on day 11, and comes off the beds and not off medicine or X-rays.
- The price is the one that the ward had when the patient came to it, so a new price never changes a bill that has begun.

## Two nurses, one bed

Both see that bed 4 is free and press Admit. Checking first and saving after is not enough, because the second check can fall between the two. Here every change is one transaction that locks the database before it looks. On top of that, an index refuses a second patient in a bed, and a second bed for a patient, whatever the code does. One test lets 20 people press at the same moment through two copies of the program, and one of them gets the bed.

## Privacy

Everything needs a sign-in, and a sign-in ends after 12 hours. Nursing and billing are separate roles. Five wrong passwords stop more tries for a quarter of an hour. Forms sent from another website are refused. It listens on this computer only, unless you set `HOST`, and it should then stand behind a web server with a certificate and `HTTPS=1`.

## Tests

```bash
./gradlew test
./gradlew installDist && cd e2e && npm ci && npm test    # the pages in Chrome
```

The bill is checked at its edges (10 and 11 days, one hour, midnight, two moves in an afternoon), and with 500 random stays whose days must always add up to the nights.

## Not covered

- It holds no medical information, on purpose: no diagnoses, notes or prescriptions.
- Beds can't be booked ahead for a planned admission.
- Nothing is sent to an insurer or to M-Pesa. A payment is only written down.
