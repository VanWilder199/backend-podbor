---
name: auto-skill-photo-organization-patterns
description: How real products organize photos in vehicle inspection reports — guided slots vs free gallery, order, reordering, damage linking (project)
source: auto-skill
extracted_at: '2026-10-13T12:38:00.754Z'
---

## Research summary

When designing photo organization for a vehicle inspection report product, the market strongly favors **guided capture with predefined slots/groups** over free galleries.

### Key findings (with sources)

**1. Dominant approach: guided slots/groups (Option B/C)**
- DetailProof uses 16 fixed slots (front, bumpers, hood, glass, sides, roof, wheels, interior) — detailproof.app
- Progressive Guided Photo requires specific shots (close-up damage + wide shot of whole windshield) — progressive.com
- Auction inspection templates define shot lists by zone (exterior, interior, engine, undercarriage) — photo-reports.online, eriksolsen.com
- PAVE uses guided capture in ~60 seconds — pave.ai
- RentalShield uses 19 zones with pre/post photos per zone — App Store

**2. Order is set by slot dictionary, not by position or timestamp**
- Fixed slot order in DetailProof
- Zone-based order in auction templates
- No confirmed example of manual reordering in inspection products

**3. Manual reordering (drag-and-drop) is technically common (SortableJS, react-photo-gallery) but NOT confirmed as a requirement in inspection products**
- This is a weak assumption — do not bake into schema without validation

**4. Photos outside slots ("other")**
- Auction templates allow "additional defect photos" as bonus, but no separate "other" slot confirmed
- Weakly confirmed

**5. Photo-to-damage/panel linking is well-established**
- Bubble: attach photos to damage descriptions
- GetAFix: photos attached to checklist items
- NexPTG: paint thickness measurements overlaid on photos
- Inspektlabs/Ravin AI: AI detects damage from photos

**6. Public API data models with explicit `slot`/`shot`/`position`/`required` fields — NOT found**
- No public API docs expose these field names
- This is a gap — verify with real products before finalizing schema

## Practical recommendations for our product

- **Panel LKП (15 panels)**: use slots — each panel has a predefined photo slot (general view, measurement overlay). This is the strongest pattern from the market.
- **4 mandatory photos** (odometer, VIN, inspector, car+inspector): use required slots — non-negotiable.
- **Section photos (body, interior, engine, etc.)**: use group-based slots within each section.
- **"Other" photos**: add a free-form group at the end of each section, not a flat global gallery.
- **Photo-to-damage linking**: support attaching photos to specific defects/measurements.
- **Manual reordering**: do NOT bake into schema yet — validate with users first.

## Sources
- https://www.detailproof.app/
- https://apps.apple.com/ru/app/detailproof-detailer-reports/id6766636855
- https://www.progressive.com/claims/faq/guided-photo/
- https://photo-reports.online/en/inspection-documents/vehicle-auction-inspection-report
- https://eriksolsen.com/photography/shot-list/
- https://getafixapp.com/blog/used-car-inspection-checklist-guide
- https://nexdiag.com/
- https://apps.apple.com/us/app/nexptg/id1316943346
- https://apps.apple.com/ru/app/rentalshield-car-inspection/id6814520987
- https://pave.ai/
- https://github.com/SortableJS/Sortable
