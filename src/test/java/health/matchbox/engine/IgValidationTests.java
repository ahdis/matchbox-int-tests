package health.matchbox.engine;

import ca.uhn.fhir.jpa.packages.loader.*;
import ch.ahdis.matchbox.engine.*;
import org.hl7.fhir.r4.model.*;
import org.hl7.fhir.utilities.FhirPublication;
import org.hl7.fhir.utilities.*;
import org.hl7.fhir.utilities.npm.*;
import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.*;
import org.junit.jupiter.params.provider.*;
import org.slf4j.Logger;
import org.slf4j.*;

import java.io.*;
import java.net.*;
import java.util.*;
import java.util.function.*;
import java.util.stream.*;

/**
 * A test bench to load IGs in matchbox-engine and validate all their examples.
 *
 * @author Quentin Ligier
 **/
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class IgValidationTests {
	private static final Logger log = LoggerFactory.getLogger(IgValidationTests.class);

	private static final String EMED = "https://fhir.ch/ig/ch-emed/6.0.0/package.tgz";
	private static final List<String> IGS = List.of(
		"https://fhir.ch/ig/ch-core/6.0.0/package.tgz",
		"https://hl7.org/fhir/extensions/5.3.0-ballot-tc1/package.tgz",
		EMED
	);


	private final MatchboxEngine engine;

	public IgValidationTests() throws IOException, URISyntaxException {
		this.engine = this.getEngine();
		this.engine.initTxCache(System.getProperty("user.dir") + File.separator + "txCache");
		this.engine.getContext().setCachingAllowed(true);
		this.engine.addSuppressedError("XHTML_XHTML_Attribute_Illegal", ".*");
		this.engine.addSuppressedError("http://hl7.org/fhir/StructureDefinition/Narrative#txt-1", ".*");
		PackageLoaderSvc loader = new PackageLoaderSvc();
		for (final String ig : IGS) {
			InputStream inputStream = new ByteArrayInputStream(loader.loadPackageUrlContents(ig));
			this.engine.loadPackage(inputStream);
		}
		log.info("------- Initialized --------");
	}

	@ParameterizedTest(name = "{0}")
	@MethodSource("provideResources")
	void testValidate(final String name, final Resource resource) throws Exception {
		log.info("Validating resource %s".formatted(name));
		if (!resource.getMeta().hasProfile()) {
			Assumptions.abort("No meta.profile found, unable to validate this resource");
		}
		final OperationOutcome outcome = this.engine.validate(resource,
																				resource.getMeta().getProfile().get(0).getValue());

		final List<OperationOutcome.OperationOutcomeIssueComponent> errors = outcome.getIssue().stream()
			.filter(issue -> OperationOutcome.IssueSeverity.FATAL == issue.getSeverity() || OperationOutcome.IssueSeverity.ERROR == issue.getSeverity())
			.toList();

		final Map<OperationOutcome.IssueSeverity, Long> count = outcome.getIssue().stream()
			.map(OperationOutcome.OperationOutcomeIssueComponent::getSeverity)
			.collect(Collectors.groupingBy(Function.identity(), Collectors.counting()));
		for (final var c : count.entrySet()) {
			log.info(c.getKey().name() + " " + c.getValue());
		}

		for (final var issue : outcome.getIssue()) {
			log.error(String.format("[%s][%s] %s",
											issue.getSeverity().name(),
											issue.getCode().name(),
											issue.getDetails().getText()));
		}

		if (!errors.isEmpty()) {
			String responseInJson = new org.hl7.fhir.r4.formats.JsonParser().composeString(outcome);
			String resourceInJson = new org.hl7.fhir.r4.formats.JsonParser().composeString(resource);
			log.error("Validation Errors " + "\noutcome:\n" + responseInJson + "\nresource\n" + resourceInJson);
		}
		assertTrue(errors.isEmpty());
	}

	public static org.hl7.fhir.r4.model.Resource removeHtml(org.hl7.fhir.r4.model.Resource r) {
		if (r instanceof final org.hl7.fhir.r4.model.DomainResource dr) {
			dr.setText(null);
			for (org.hl7.fhir.r4.model.Resource c : dr.getContained()) {
				removeHtml(c);
			}
		}
		if (r instanceof final org.hl7.fhir.r4.model.Bundle dr) {
			for (org.hl7.fhir.r4.model.Bundle.BundleEntryComponent entry : dr.getEntry()) {
				removeHtml(entry.getResource());
			}
		}
		return r;
	}

	public static Stream<Arguments> provideResources() throws Exception {
		List<Arguments> arguments = new ArrayList<>();
		for (final String ig : IGS) {
			if (!ig.equals(EMED)) {
				// only validate bundles for EMED
				continue;
			}
			Map<String, byte[]> source = fetchByPackage(ig, true);
			for (Map.Entry<String, byte[]> t : source.entrySet()) {
				String fn = t.getKey();
				if (!exemptFile(fn, ig)) {
					Resource r = null;
					if (fn.endsWith(".xml") && !fn.endsWith("template.xml"))
						r = new org.hl7.fhir.r4.formats.XmlParser().parse(new ByteArrayInputStream(t.getValue()));
					else if (fn.endsWith(".json") && !fn.endsWith("template.json"))
						r = new org.hl7.fhir.r4.formats.JsonParser().parse(new ByteArrayInputStream(t.getValue()));
					else if (fn.endsWith(".txt") || fn.endsWith(".map"))
						r = new org.hl7.fhir.r4.utils.StructureMapUtilities(null).parse(new String(t.getValue()), fn);
					else
						throw new Exception("Unsupported format for " + fn);
					r = removeHtml(r);
					if (r != null) {
						arguments.add(Arguments.of(ig + "-" + r.getResourceType() + "-" + r.getId(), r));
					}
				}
			}
		}
		return arguments.stream();
	}


	private static boolean exemptFile(String fn, String ig) {
		if (Utilities.existsInList(fn, "spec.internals", "version.info", "schematron.zip", "package.json")) {
			return true;
		}
		// only validate bundles for EMED
		if (EMED.equals(ig) && !fn.startsWith("Bundle")) {
			return true;
		}

		// As of 10/12/2026, the terminology server is not able to validate those resources correctly
		return EMED.equals(ig) &&
			(fn.startsWith("Bundle-1-1-MedicationTreatmentPlan") ||
				fn.startsWith("Bundle-3-2-MedicationDispense"));
	}

	private static Map<String, byte[]> fetchByPackage(String url, boolean examples) throws Exception {
		PackageLoaderSvc loader = new PackageLoaderSvc();
		InputStream inputStream = new ByteArrayInputStream(loader.loadPackageUrlContents(url));
		NpmPackage pi = NpmPackage.fromPackage(inputStream, null, true);
		return loadPackage(pi, examples);
	}

	public static Map<String, byte[]> loadPackage(NpmPackage pi, boolean examples) throws Exception {
		Map<String, byte[]> res = new HashMap<>();
		if (pi != null) {
			if (examples) {
				// IG Publisher builds may put the examples into 'examples' instead of 'example' (ch-elm CI build)
				for (String folder : List.of("example", "examples")) {
					for (String s : pi.list(folder)) {
						if (process(s)) {
							res.put(s, FileUtilities.streamToBytes(pi.load(folder, s)));
						}
					}
				}
			} else {
				for (String s : pi.list("package")) {
					if (process(s)) {
						res.put(s, FileUtilities.streamToBytes(pi.load("package", s)));
					}
				}
			}
		}
		return res;
	}

	public static boolean process(String file) {
		if (file == null) {
			return false;
		}
		if ("ig-r4.json".equals(file)) {
			return false;
		}
		if ("package.json".equals(file)) {
			return false;
		}
		return !file.startsWith("ConceptMap-");
	}

	/**
	 * Initialize a R4 matchbox engine with no terminology server.
	 */
	private MatchboxEngine getEngine() throws IOException, URISyntaxException {
		final var newEngine = new MatchboxEngine.MatchboxEngineBuilder()
			.getEngineR4();
//		newEngine.setTerminologyServer("http://tx.fhir.org", null, FhirPublication.R4, false);
		newEngine.setTerminologyServer("http://tx.fhir.org", null, FhirPublication.R4, true);
		newEngine.getContext().setCanRunWithoutTerminology(false);
		newEngine.getContext().setNoTerminologyServer(false);
		newEngine.setDisplayWarnings(true);
		return newEngine;
	}
}
