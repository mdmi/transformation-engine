/*
 * MDIX - Model Driven Message Interoperability Runtime.
 * ...
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package org.mdmi.core.engine.semanticprocessors;

import org.mdmi.SemanticElement;
import org.mdmi.core.ElementValueSet;
import org.mdmi.core.IElementValue;
import org.mdmi.core.engine.XValue;

/**
 * Processes semantic models for normalization.
 */
public class Normalizer extends ConfigurableSemanticProcessor {

	/**
	 * Processes the semantic model by normalizing relationships.
	 *
	 * @param elementSet
	 *            the set of element values to process
	 */
	@Override
	public void processSemanticModel(ElementValueSet elementSet) {

		for (IElementValue xelementToBeNormalized : elementSet.getAllElementValues()) {
			SemanticElement se = xelementToBeNormalized.getSemanticElement();

			if (se.getRelationshipByName("NORMALIZE") != null &&
					se.getRelationshipByName("NORMALIZE").getRelatedSemanticElement() != null) {

				String refValue = extractReferenceValue(xelementToBeNormalized);
				SemanticElement parent = se.getRelationshipByName("NORMALIZE").getRelatedSemanticElement();

				for (IElementValue newParentForNormal : elementSet.getElementValuesByName(parent)) {
					String idValue = extractIdValue(parent, newParentForNormal);

					if (xelementToBeNormalized.getParent() != null) {
						xelementToBeNormalized.getParent().removeChild(xelementToBeNormalized);
					}
					newParentForNormal.addChild(xelementToBeNormalized);
					xelementToBeNormalized.setParent(newParentForNormal);
					// newParentForNormal.removeChild(xelementToBeNormalized);

					// if (refValue.equals(idValue) && parentValue.getChildren() != null) {
					// for (IElementValue child : parentValue.getChildren()) {
					// semanticElement.addChild(child);
					// }
					// parentValue}
				}
			}
		}
	}

	/**
	 * Extracts the reference value from a semantic element.
	 *
	 * @param semanticElement
	 *            the semantic element to process
	 * @return the extracted reference value
	 */
	private String extractReferenceValue(IElementValue semanticElement) {
		String refValue = "";

		if (semanticElement.getChildren() != null) {
			for (IElementValue child : semanticElement.getChildren()) {
				if (child.getSemanticElement().getSyntaxNode() != null &&
						"reference".equals(child.getSemanticElement().getSyntaxNode().getLocation())) {

					XValue xvalue = (XValue) child.getXValue();
					refValue = (String) xvalue.getValueByName("value");
					refValue = refValue.substring(refValue.lastIndexOf('/') + 1);
				}
			}
		} else {
			XValue xvalue = (XValue) semanticElement.getXValue();
			refValue = (String) xvalue.getValueByName("value");
		}

		return refValue;
	}

	/**
	 * Extracts the ID value from a parent semantic element.
	 *
	 * @param parent
	 *            the parent semantic element
	 * @param parentValue
	 *            the value of the parent element
	 * @return the extracted ID value
	 */
	private String extractIdValue(SemanticElement parent, IElementValue parentValue) {
		String idValue = "";

		if ("Container".equals(parent.getDatatype().getName())) {
			for (IElementValue id : parentValue.getChildren()) {
				if (id.getSemanticElement().getSyntaxNode() != null &&
						"id".equals(id.getSemanticElement().getSyntaxNode().getLocation())) {

					XValue xvalue = (XValue) id.getXValue();
					idValue = (String) xvalue.getValueByName("value");
					break;
				}
			}
		}

		return idValue;
	}
}
